// Host-side unit tests (pio test -e native) for the Arduino-free parts of the firmware:
// color math, palette interpolation, enable masks, the random cycling choice, time-of-day helpers
// and the formats of the LED mapping mode (base64 frame mask, map file header, room for the map).
#include <unity.h>
#include <math.h>
#include <string.h>
#include "color.h"
#include "palette.h"
#include "enable_mask.h"
#include "cycling.h"
#include "time_of_day.h"
#include "map_codec.h"

// the firmware defines these in Liana.cpp
static unsigned int rngState = 12345;
unsigned int rng() {
    rngState = rngState * 1103515245u + 12345u;
    return rngState;
}
byte rngb() { return (byte)(rng() >> 16); }

void setUp(void) {}
void tearDown(void) {}

// ---------- Color ----------

void test_color_from_code() {
    Color c(0x123456);
    TEST_ASSERT_EQUAL_UINT8(0x12, c.r);
    TEST_ASSERT_EQUAL_UINT8(0x34, c.g);
    TEST_ASSERT_EQUAL_UINT8(0x56, c.b);
}

void test_color_interpolate_endpoints() {
    Color a(10, 20, 30), b(110, 120, 130);
    Color x0 = a.interpolate(b, 0.0f);
    Color x1 = a.interpolate(b, 1.0f);
    Color xh = a.interpolate(b, 0.5f);
    TEST_ASSERT_EQUAL_UINT8(10, x0.r);
    TEST_ASSERT_EQUAL_UINT8(110, x1.r);
    TEST_ASSERT_EQUAL_UINT8(60, xh.r);
    TEST_ASSERT_EQUAL_UINT8(80, xh.b);
}

void test_color_fade_saturates_at_zero() {
    Color c(5, 100, 255);
    c.fade(50);
    TEST_ASSERT_EQUAL_UINT8(0, c.r);
    TEST_ASSERT_EQUAL_UINT8(50, c.g);
    TEST_ASSERT_EQUAL_UINT8(205, c.b);
}

void test_color_add_saturates_at_255() {
    Color c(200, 10, 0);
    c.addSaturate(Color(100, 10, 0));
    TEST_ASSERT_EQUAL_UINT8(255, c.r);
    TEST_ASSERT_EQUAL_UINT8(20, c.g);
    TEST_ASSERT_EQUAL_UINT8(0, c.b);
}

void test_color_brightness_scales() {
    Color c(255, 128, 0);
    Color d = c.brightness(127);
    TEST_ASSERT_EQUAL_UINT8(127, d.r);
    TEST_ASSERT_EQUAL_UINT8(63, d.g);
    TEST_ASSERT_EQUAL_UINT8(0, d.b);
}

void test_color_from_hex_valid() {
    Color c;
    TEST_ASSERT_TRUE(colorFromHex("#123456", c));
    TEST_ASSERT_EQUAL_UINT8(0x12, c.r);
    TEST_ASSERT_EQUAL_UINT8(0x34, c.g);
    TEST_ASSERT_EQUAL_UINT8(0x56, c.b);
    TEST_ASSERT_TRUE(colorFromHex("#fFaB09", c));
    TEST_ASSERT_EQUAL_UINT8(0xFF, c.r);
    TEST_ASSERT_EQUAL_UINT8(0xAB, c.g);
    TEST_ASSERT_EQUAL_UINT8(0x09, c.b);
}

void test_color_from_hex_invalid_keeps_color() {
    Color c(1, 2, 3);
    TEST_ASSERT_FALSE(colorFromHex(nullptr, c));
    TEST_ASSERT_FALSE(colorFromHex("", c));
    TEST_ASSERT_FALSE(colorFromHex("123456", c));
    TEST_ASSERT_FALSE(colorFromHex("#12345", c));
    TEST_ASSERT_FALSE(colorFromHex("#1234567", c));
    TEST_ASSERT_FALSE(colorFromHex("#12345g", c));
    TEST_ASSERT_FALSE(colorFromHex("#12 456", c));
    TEST_ASSERT_EQUAL_UINT8(1, c.r);
    TEST_ASSERT_EQUAL_UINT8(2, c.g);
    TEST_ASSERT_EQUAL_UINT8(3, c.b);
}

void test_color_diff() {
    TEST_ASSERT_EQUAL_INT(0, Color(1, 2, 3).colorDiff(Color(1, 2, 3)));
    TEST_ASSERT_EQUAL_INT(255 * 3, Color(0, 0, 0).colorDiff(Color(255, 255, 255)));
}

// ---------- Palette ----------

static Color palColors[] = { 0xFF0000, 0x00FF00, 0x0000FF };
static Palette pal = { 3, palColors };

void test_palette_endpoints() {
    Color first = pal.getPalColor(0.0f);
    Color last = pal.getPalColor(1.0f);
    TEST_ASSERT_EQUAL_UINT8(255, first.r);
    TEST_ASSERT_EQUAL_UINT8(0, first.b);
    TEST_ASSERT_EQUAL_UINT8(0, last.r);
    TEST_ASSERT_EQUAL_UINT8(255, last.b);
}

void test_palette_middle_is_second_color() {
    Color mid = pal.getPalColor(0.5f);
    TEST_ASSERT_EQUAL_UINT8(0, mid.r);
    TEST_ASSERT_EQUAL_UINT8(255, mid.g);
    TEST_ASSERT_EQUAL_UINT8(0, mid.b);
}

void test_palette_cycle_wraps_to_first_color() {
    Color c0 = pal.getPalColorCycle(0.0f);
    Color cAlmost1 = pal.getPalColorCycle(0.999f);
    TEST_ASSERT_EQUAL_UINT8(255, c0.r);
    // just before the end the color approaches the first one again
    TEST_ASSERT_TRUE(cAlmost1.r > 200);
    TEST_ASSERT_TRUE(cAlmost1.b < 60);
}

void test_palette_different_color_differs() {
    Color c = pal.getDifferentColor(Color(0xFF0000));
    TEST_ASSERT_TRUE(c.colorDiff(Color(0xFF0000)) > 0);
}

// ---------- enable masks ----------

void test_enabled_count_counts_zero_bits() {
    TEST_ASSERT_EQUAL_INT(10, enabledCount(0, 10));
    TEST_ASSERT_EQUAL_INT(8, enabledCount(0x0003, 10));
    // bits above `count` are ignored
    TEST_ASSERT_EQUAL_INT(10, enabledCount(0xFC00, 10));
}

void test_is_enabled_range() {
    TEST_ASSERT_TRUE(isEnabled(0x0002, 0, 10));
    TEST_ASSERT_FALSE(isEnabled(0x0002, 1, 10));
    TEST_ASSERT_FALSE(isEnabled(0, 10, 10));
    TEST_ASSERT_FALSE(isEnabled(0, -1, 10));
}

void test_with_enabled_sets_and_clears() {
    uint16_t m = withEnabled(0, 3, 10, false);
    TEST_ASSERT_EQUAL_UINT16(0x0008, m);
    m = withEnabled(m, 3, 10, true);
    TEST_ASSERT_EQUAL_UINT16(0, m);
    // out of range leaves the mask unchanged
    TEST_ASSERT_EQUAL_UINT16(0x0008, withEnabled(0x0008, 12, 10, false));
}

// ---------- cycling ----------

static int nextRandom = 0;
static int fakeRandom(int from, int to) {
    int span = to - from;
    return from + (span > 0 ? (nextRandom % span) : 0);
}

void test_pick_skips_disabled_and_current() {
    // 10 effects, 1..9 cycle, 2 and 3 disabled, current is 1 -> candidates 4..9
    uint16_t mask = withEnabled(withEnabled(0, 2, 10, false), 3, 10, false);
    nextRandom = 0;
    TEST_ASSERT_EQUAL_INT(4, pickRandomEnabled(mask, 10, 1, 10, 1, fakeRandom));
    nextRandom = 5;
    TEST_ASSERT_EQUAL_INT(9, pickRandomEnabled(mask, 10, 1, 10, 1, fakeRandom));
}

void test_pick_returns_minus_one_without_candidates() {
    // everything but effect 5 disabled and 5 is the current one
    uint16_t mask = 0x03FF & ~(1u << 5);
    TEST_ASSERT_EQUAL_INT(-1, pickRandomEnabled(mask, 10, 1, 10, 5, fakeRandom));
    // with nothing excluded the only enabled one is chosen
    TEST_ASSERT_EQUAL_INT(5, pickRandomEnabled(mask, 10, 1, 10, -1, fakeRandom));
}

void test_pick_never_returns_start_animation() {
    for (nextRandom = 0; nextRandom < 20; nextRandom++) {
        int r = pickRandomEnabled(0, 10, 1, 10, -1, fakeRandom);
        TEST_ASSERT_TRUE(r >= 1 && r <= 9);
    }
}

// ---------- Time of day ----------

void test_parse_time_of_day_valid() {
    TEST_ASSERT_EQUAL_INT(0, parseTimeOfDay("00:00"));
    TEST_ASSERT_EQUAL_INT(21 * 60 + 15, parseTimeOfDay("21:15"));
    TEST_ASSERT_EQUAL_INT(6 * 60 + 5, parseTimeOfDay("6:05"));
    TEST_ASSERT_EQUAL_INT(23 * 60 + 59, parseTimeOfDay("23:59:30"));
}

void test_parse_time_of_day_invalid() {
    TEST_ASSERT_EQUAL_INT(-1, parseTimeOfDay(nullptr));
    TEST_ASSERT_EQUAL_INT(-1, parseTimeOfDay(""));
    TEST_ASSERT_EQUAL_INT(-1, parseTimeOfDay("21"));
    TEST_ASSERT_EQUAL_INT(-1, parseTimeOfDay("24:00"));
    TEST_ASSERT_EQUAL_INT(-1, parseTimeOfDay("12:60"));
    TEST_ASSERT_EQUAL_INT(-1, parseTimeOfDay("12:5x"));
    TEST_ASSERT_EQUAL_INT(-1, parseTimeOfDay("123:00"));
    TEST_ASSERT_EQUAL_INT(-1, parseTimeOfDay(":30"));
    TEST_ASSERT_EQUAL_INT(-1, parseTimeOfDay("12:"));
    TEST_ASSERT_EQUAL_INT(-1, parseTimeOfDay("1:2:3:4"));
}

void test_format_time_of_day() {
    char buf[6];
    formatTimeOfDay(0, buf);
    TEST_ASSERT_EQUAL_STRING("00:00", buf);
    formatTimeOfDay(21 * 60 + 5, buf);
    TEST_ASSERT_EQUAL_STRING("21:05", buf);
    formatTimeOfDay(23 * 60 + 59, buf);
    TEST_ASSERT_EQUAL_STRING("23:59", buf);
    TEST_ASSERT_EQUAL_INT(21 * 60 + 5, parseTimeOfDay("21:05"));
}

void test_daily_window_same_day() {
    // 08:30..17:45
    TEST_ASSERT_FALSE(isInDailyWindow(8 * 60 + 29, 8 * 60 + 30, 17 * 60 + 45));
    TEST_ASSERT_TRUE(isInDailyWindow(8 * 60 + 30, 8 * 60 + 30, 17 * 60 + 45));
    TEST_ASSERT_TRUE(isInDailyWindow(17 * 60 + 44, 8 * 60 + 30, 17 * 60 + 45));
    TEST_ASSERT_FALSE(isInDailyWindow(17 * 60 + 45, 8 * 60 + 30, 17 * 60 + 45));
}

void test_daily_window_crosses_midnight() {
    // 21:15..06:30
    int from = 21 * 60 + 15, to = 6 * 60 + 30;
    TEST_ASSERT_FALSE(isInDailyWindow(21 * 60 + 14, from, to));
    TEST_ASSERT_TRUE(isInDailyWindow(21 * 60 + 15, from, to));
    TEST_ASSERT_TRUE(isInDailyWindow(23 * 60 + 59, from, to));
    TEST_ASSERT_TRUE(isInDailyWindow(0, from, to));
    TEST_ASSERT_TRUE(isInDailyWindow(6 * 60 + 29, from, to));
    TEST_ASSERT_FALSE(isInDailyWindow(6 * 60 + 30, from, to));
    TEST_ASSERT_FALSE(isInDailyWindow(12 * 60, from, to));
}

void test_daily_window_empty() {
    TEST_ASSERT_FALSE(isInDailyWindow(0, 600, 600));
    TEST_ASSERT_FALSE(isInDailyWindow(600, 600, 600));
}

// ---------- mapping mode: base64 ----------

static const unsigned MAP_MAX_LEDS = 1024; // MAXLEDS of config.h, which needs a board to be included

static int decode(const char* text, uint8_t* out, size_t cap) {
    return b64Decode(text, strlen(text), out, cap);
}

// reference encoder, with padding; `out` must hold 4 * ceil(len / 3) + 1 characters
static void encode(const uint8_t* in, size_t len, char* out) {
    static const char ALPHABET[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    size_t o = 0;
    for (size_t i = 0; i < len; i += 3) {
        uint32_t v = (uint32_t)in[i] << 16;
        if (i + 1 < len) v |= (uint32_t)in[i + 1] << 8;
        if (i + 2 < len) v |= in[i + 2];
        out[o++] = ALPHABET[(v >> 18) & 63];
        out[o++] = ALPHABET[(v >> 12) & 63];
        out[o++] = (i + 1 < len) ? ALPHABET[(v >> 6) & 63] : '=';
        out[o++] = (i + 2 < len) ? ALPHABET[v & 63] : '=';
    }
    out[o] = '\0';
}

// the vector of docs/mapping.md: 10 LEDs, all lit, are the bytes FF 03
void test_b64_golden_ten_leds_all_lit() {
    uint8_t out[4] = { 0xAA, 0xAA, 0xAA, 0xAA };
    TEST_ASSERT_EQUAL_INT(2, decode("/wM=", out, sizeof(out)));
    TEST_ASSERT_EQUAL_HEX8(0xFF, out[0]);
    TEST_ASSERT_EQUAL_HEX8(0x03, out[1]);
    TEST_ASSERT_EQUAL_HEX8(0xAA, out[2]); // nothing past the decoded bytes is touched

    uint8_t bare[2] = { 0, 0 };
    TEST_ASSERT_EQUAL_INT(2, decode("/wM", bare, sizeof(bare))); // the padding is not required
    TEST_ASSERT_EQUAL_HEX8(0xFF, bare[0]);
    TEST_ASSERT_EQUAL_HEX8(0x03, bare[1]);

    TEST_ASSERT_EQUAL_UINT(2, mapMaskBytes(10));
    for (int i = 0; i < 10; i++) TEST_ASSERT_TRUE(mapMaskBit(out, i));
    for (int i = 10; i < 16; i++) TEST_ASSERT_FALSE(mapMaskBit(out, i)); // spare bits of the last byte
}

void test_b64_known_texts() {
    uint8_t out[8];
    TEST_ASSERT_EQUAL_INT(0, decode("", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(3, decode("TWFu", out, sizeof(out)));
    TEST_ASSERT_EQUAL_MEMORY("Man", out, 3);
    TEST_ASSERT_EQUAL_INT(2, decode("TWE=", out, sizeof(out)));
    TEST_ASSERT_EQUAL_MEMORY("Ma", out, 2);
    TEST_ASSERT_EQUAL_INT(2, decode("TWE", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(1, decode("TQ==", out, sizeof(out)));
    TEST_ASSERT_EQUAL_MEMORY("M", out, 1);
    TEST_ASSERT_EQUAL_INT(1, decode("TQ", out, sizeof(out)));
    // '+' and '/' are the last two characters of the standard alphabet
    TEST_ASSERT_EQUAL_INT(3, decode("+/+/", out, sizeof(out)));
    TEST_ASSERT_EQUAL_HEX8(0xFB, out[0]);
    TEST_ASSERT_EQUAL_HEX8(0xFF, out[1]);
    TEST_ASSERT_EQUAL_HEX8(0xBF, out[2]);
}

void test_b64_round_trip_of_every_mask_size() {
    uint8_t in[130], out[130];
    char text[4 * 44 + 1];
    for (size_t len = 0; len <= sizeof(in); len++) {
        for (size_t i = 0; i < len; i++) in[i] = (uint8_t)(i * 37 + len * 11 + 5);
        encode(in, len, text);
        memset(out, 0, sizeof(out));
        TEST_ASSERT_EQUAL_INT((int)len, decode(text, out, sizeof(out)));
        if (len > 0) TEST_ASSERT_EQUAL_MEMORY(in, out, len); // Unity refuses to compare nothing
        // the same text without its padding
        size_t n = strlen(text);
        while (n > 0 && text[n - 1] == '=') text[--n] = '\0';
        memset(out, 0, sizeof(out));
        TEST_ASSERT_EQUAL_INT((int)len, decode(text, out, sizeof(out)));
        if (len > 0) TEST_ASSERT_EQUAL_MEMORY(in, out, len); // Unity refuses to compare nothing
    }
}

void test_b64_rejects_bad_characters() {
    uint8_t out[8];
    TEST_ASSERT_EQUAL_INT(-1, decode("/w M", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("/wM\n", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode(" /wM", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("_wM=", out, sizeof(out))); // URL-safe alphabet
    TEST_ASSERT_EQUAL_INT(-1, decode("-wM=", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("/wM*", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("/w\xC3\xBF", out, sizeof(out))); // not ASCII
    TEST_ASSERT_EQUAL_INT(-1, decode("=wM=", out, sizeof(out))); // padding anywhere but at the end
    TEST_ASSERT_EQUAL_INT(-1, decode("/=M=", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("/wM=/wM=", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, b64Decode("/wM\0", 4, out, sizeof(out))); // a NUL inside the given length
    TEST_ASSERT_EQUAL_INT(-1, b64Decode(nullptr, 0, out, sizeof(out)));
}

void test_b64_rejects_truncated_text_and_wrong_padding() {
    uint8_t out[8];
    TEST_ASSERT_EQUAL_INT(-1, decode("/", out, sizeof(out)));     // one character carries no byte
    TEST_ASSERT_EQUAL_INT(-1, decode("/wM=/", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("TWFuT", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("/wM==", out, sizeof(out))); // one '=' too many
    TEST_ASSERT_EQUAL_INT(-1, decode("/wM===", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("TQ=", out, sizeof(out)));   // one '=' too few
    TEST_ASSERT_EQUAL_INT(-1, decode("TWFu=", out, sizeof(out))); // nothing to pad
    TEST_ASSERT_EQUAL_INT(-1, decode("=", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("====", out, sizeof(out)));
    // bits left over after the last whole byte must be zero: "/wM" is FF 03, "/wN" has one of them set
    TEST_ASSERT_EQUAL_INT(-1, decode("/wN=", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("/wN", out, sizeof(out)));
    TEST_ASSERT_EQUAL_INT(-1, decode("TR==", out, sizeof(out)));
}

void test_b64_output_bound() {
    uint8_t out[4] = { 0x55, 0x55, 0x55, 0x55 };
    TEST_ASSERT_EQUAL_INT(-1, decode("TWFu", out, 2));
    TEST_ASSERT_EQUAL_INT(-1, decode("TWE=", out, 1));
    TEST_ASSERT_EQUAL_INT(-1, decode("TQ", out, 0));
    for (int i = 0; i < 4; i++) TEST_ASSERT_EQUAL_HEX8(0x55, out[i]); // refused before anything is written
    TEST_ASSERT_EQUAL_INT(3, decode("TWFu", out, 3));
    TEST_ASSERT_EQUAL_HEX8(0x55, out[3]);

    // the largest mask, of MAP_MAX_LEDS LEDs, fits its buffer exactly; one LED more does not
    uint8_t in[129], mask[128];
    char text[4 * 43 + 1];
    memset(in, 0xFF, sizeof(in));
    TEST_ASSERT_EQUAL_UINT(sizeof(mask), mapMaskBytes(MAP_MAX_LEDS));
    encode(in, 128, text);
    TEST_ASSERT_EQUAL_INT(128, decode(text, mask, sizeof(mask)));
    encode(in, 129, text);
    TEST_ASSERT_EQUAL_INT(-1, decode(text, mask, sizeof(mask)));
}

// ---------- mapping mode: frame mask ----------

void test_mask_bytes() {
    TEST_ASSERT_EQUAL_UINT(0, mapMaskBytes(0));
    TEST_ASSERT_EQUAL_UINT(1, mapMaskBytes(1));
    TEST_ASSERT_EQUAL_UINT(1, mapMaskBytes(8));
    TEST_ASSERT_EQUAL_UINT(2, mapMaskBytes(9));
    TEST_ASSERT_EQUAL_UINT(13, mapMaskBytes(100));
    TEST_ASSERT_EQUAL_UINT(25, mapMaskBytes(200));
    TEST_ASSERT_EQUAL_UINT(128, mapMaskBytes(1024));
}

void test_mask_bit_order_is_lowest_bit_first() {
    const uint8_t mask[3] = { 0x01, 0x80, 0x06 };
    TEST_ASSERT_TRUE(mapMaskBit(mask, 0));
    TEST_ASSERT_FALSE(mapMaskBit(mask, 1));
    TEST_ASSERT_FALSE(mapMaskBit(mask, 7));
    TEST_ASSERT_FALSE(mapMaskBit(mask, 8));
    TEST_ASSERT_TRUE(mapMaskBit(mask, 15));
    TEST_ASSERT_FALSE(mapMaskBit(mask, 16));
    TEST_ASSERT_TRUE(mapMaskBit(mask, 17));
    TEST_ASSERT_TRUE(mapMaskBit(mask, 18));
    TEST_ASSERT_FALSE(mapMaskBit(mask, 19));
}

// a mask of the wrong length is told from the right one by the number of decoded bytes
void test_mask_of_wrong_length_is_detected() {
    uint8_t out[8];
    size_t need = mapMaskBytes(10);
    TEST_ASSERT_TRUE(decode("/wM=", out, sizeof(out)) == (int)need);
    TEST_ASSERT_FALSE(decode("/w==", out, sizeof(out)) == (int)need); // 8 LEDs
    TEST_ASSERT_FALSE(decode("/wMA", out, sizeof(out)) == (int)need); // 24 LEDs
    TEST_ASSERT_FALSE(decode("", out, sizeof(out)) == (int)need);
}

void test_map_frame_time() {
    TEST_ASSERT_EQUAL_INT(1, mapFrameMs(1, 3));      // 330 us
    TEST_ASSERT_EQUAL_INT(4, mapFrameMs(100, 3));    // 3.3 ms
    TEST_ASSERT_EQUAL_INT(7, mapFrameMs(200, 3));    // 6.3 ms
    TEST_ASSERT_EQUAL_INT(32, mapFrameMs(1024, 3));  // 31.02 ms
    TEST_ASSERT_EQUAL_INT(42, mapFrameMs(1024, 4));  // 41.26 ms, RGBW
    TEST_ASSERT_EQUAL_INT(1, mapFrameMs(70, 1));     // exactly 1 ms
}

// ---------- mapping mode: map file ----------

static void makeHeader(uint8_t* h, unsigned count, unsigned recordSize) {
    memset(h, 0, LMAP_HEADER_SIZE);
    memcpy(h, "LMAP", 4);
    h[4] = 1;
    h[5] = 1;
    h[6] = (uint8_t)(count & 0xFF);
    h[7] = (uint8_t)(count >> 8);
    h[8] = (uint8_t)(recordSize & 0xFF);
    h[9] = (uint8_t)(recordSize >> 8);
}

void test_lmap_header_valid() {
    uint8_t h[LMAP_HEADER_SIZE];
    makeHeader(h, 200, 8);
    TEST_ASSERT_EQUAL_UINT32(200, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    TEST_ASSERT_EQUAL_UINT32(1616, lmapFileSize(200));

    makeHeader(h, 1, 8);
    TEST_ASSERT_EQUAL_UINT32(1, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    TEST_ASSERT_EQUAL_UINT32(24, lmapFileSize(1));

    makeHeader(h, 1024, 8);
    TEST_ASSERT_EQUAL_UINT32(1024, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    TEST_ASSERT_EQUAL_UINT32(8208, lmapFileSize(1024));

    // the count is little-endian whatever the host is
    makeHeader(h, 0x0102, 8);
    TEST_ASSERT_EQUAL_HEX8(0x02, h[6]);
    TEST_ASSERT_EQUAL_HEX8(0x01, h[7]);
    TEST_ASSERT_EQUAL_UINT32(258, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));

    // flags and reserved bytes are not checked; more bytes than the header may be given
    uint8_t chunk[64];
    memset(chunk, 0xEE, sizeof(chunk));
    makeHeader(chunk, 100, 8);
    chunk[5] = 0xFF;
    memset(chunk + 10, 0xFF, 6);
    TEST_ASSERT_EQUAL_UINT32(100, lmapHeaderCount(chunk, sizeof(chunk), MAP_MAX_LEDS));
}

void test_lmap_header_rejects_magic_and_version() {
    uint8_t h[LMAP_HEADER_SIZE];
    makeHeader(h, 100, 8);
    h[3] = 'Q';
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    makeHeader(h, 100, 8);
    memcpy(h, "lmap", 4);
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    makeHeader(h, 100, 8);
    h[4] = 0;
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    h[4] = 2;
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
}

void test_lmap_header_rejects_count_and_record_size() {
    uint8_t h[LMAP_HEADER_SIZE];
    makeHeader(h, 0, 8);
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    makeHeader(h, 1025, 8);
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    makeHeader(h, 65535, 8);
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    makeHeader(h, 201, 8);
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), 200));
    TEST_ASSERT_EQUAL_UINT32(201, lmapHeaderCount(h, sizeof(h), 201));

    makeHeader(h, 100, 7);
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    makeHeader(h, 100, 9);
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    makeHeader(h, 100, 0);
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    makeHeader(h, 100, 0x0800); // 8 written big-endian
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
    makeHeader(h, 100, 0x0108);
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, sizeof(h), MAP_MAX_LEDS));
}

void test_lmap_header_rejects_truncated() {
    uint8_t h[LMAP_HEADER_SIZE];
    makeHeader(h, 100, 8);
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, LMAP_HEADER_SIZE - 1, MAP_MAX_LEDS));
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, 4, MAP_MAX_LEDS));
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(h, 0, MAP_MAX_LEDS));
    TEST_ASSERT_EQUAL_UINT32(0, lmapHeaderCount(nullptr, LMAP_HEADER_SIZE, MAP_MAX_LEDS));
}

// LittleFS keeps pointers to earlier blocks at the start of every block of a file but the first. The numbers
// are what mklittlefs (littlefs itself) fits into blocks of 4096: one byte more takes one more block.
void test_lfs_blocks_capacity() {
    TEST_ASSERT_EQUAL_UINT32(0, lfsBlocksCapacity(0, 4096));
    TEST_ASSERT_EQUAL_UINT32(4096, lfsBlocksCapacity(1, 4096));
    TEST_ASSERT_EQUAL_UINT32(8188, lfsBlocksCapacity(2, 4096));
    TEST_ASSERT_EQUAL_UINT32(12276, lfsBlocksCapacity(3, 4096));
    TEST_ASSERT_EQUAL_UINT32(16368, lfsBlocksCapacity(4, 4096));
    TEST_ASSERT_EQUAL_UINT32(20452, lfsBlocksCapacity(5, 4096)); // main.js on esp01s must stay below this
    TEST_ASSERT_EQUAL_UINT32(16380, lfsBlocksCapacity(2, 8192));

    TEST_ASSERT_EQUAL_UINT32(0, lfsFileBlocks(0, 4096, 0));
    TEST_ASSERT_EQUAL_UINT32(1, lfsFileBlocks(24, 4096, 0));
    TEST_ASSERT_EQUAL_UINT32(1, lfsFileBlocks(4096, 4096, 0));
    TEST_ASSERT_EQUAL_UINT32(2, lfsFileBlocks(4097, 4096, 0));
    TEST_ASSERT_EQUAL_UINT32(2, lfsFileBlocks(8188, 4096, 0));
    TEST_ASSERT_EQUAL_UINT32(3, lfsFileBlocks(8189, 4096, 0));
    TEST_ASSERT_EQUAL_UINT32(3, lfsFileBlocks(8192, 4096, 0));  // 1022 LEDs
    TEST_ASSERT_EQUAL_UINT32(3, lfsFileBlocks(8208, 4096, 0));  // 1024 LEDs
    TEST_ASSERT_EQUAL_UINT32(2, lfsFileBlocks(8208, 8192, 0));
    // a file small enough to stay in its directory entry takes no block
    TEST_ASSERT_EQUAL_UINT32(0, lfsFileBlocks(64, 4096, 64));
    TEST_ASSERT_EQUAL_UINT32(1, lfsFileBlocks(65, 4096, 64));
    TEST_ASSERT_EQUAL_UINT32(0, lfsFileBlocks(512, 4096, 512));
    TEST_ASSERT_EQUAL_UINT32(0, lfsFileBlocks(100, 0, 0));      // no block size
}

void test_lmap_room_small_file_system() {
    // esp01s: 16 blocks of 4096 bytes, two of them free with the pages of data/, both kept in reserve
    TEST_ASSERT_TRUE(lmapWritesInPlace(65536));
    TEST_ASSERT_EQUAL_UINT32(0, lmapMaxCount(65536, 14 * 4096, 4096, 0, MAP_MAX_LEDS));
    // three free blocks leave one for the map: (4096 - 16) / 8
    TEST_ASSERT_EQUAL_UINT32(510, lmapMaxCount(65536, 13 * 4096, 4096, 0, MAP_MAX_LEDS));
    // two blocks hold 8188 bytes, not 8192: a map of 1022 LEDs would take a block of the reserve
    TEST_ASSERT_EQUAL_UINT32(1021, lmapMaxCount(65536, 12 * 4096, 4096, 0, MAP_MAX_LEDS));
    TEST_ASSERT_EQUAL_UINT32(1024, lmapMaxCount(65536, 11 * 4096, 4096, 0, MAP_MAX_LEDS));
    // written in place, the new map also gets the blocks of the old one
    TEST_ASSERT_EQUAL_UINT32(510, lmapMaxCount(65536, 14 * 4096, 4096, 4096, MAP_MAX_LEDS, 64));
    TEST_ASSERT_EQUAL_UINT32(510, lmapMaxCount(65536, 14 * 4096, 4096, 100, MAP_MAX_LEDS, 64));
    TEST_ASSERT_EQUAL_UINT32(1021, lmapMaxCount(65536, 14 * 4096, 4096, 4097, MAP_MAX_LEDS, 64));
    TEST_ASSERT_EQUAL_UINT32(1021, lmapMaxCount(65536, 14 * 4096, 4096, 8188, MAP_MAX_LEDS, 64));
    TEST_ASSERT_EQUAL_UINT32(1024, lmapMaxCount(65536, 14 * 4096, 4096, 8189, MAP_MAX_LEDS, 64)); // three blocks
    // a map of 6 LEDs (64 bytes) lives in its directory entry: removing it frees no block
    TEST_ASSERT_EQUAL_UINT32(0, lmapMaxCount(65536, 14 * 4096, 4096, 64, MAP_MAX_LEDS, 64));
    TEST_ASSERT_EQUAL_UINT32(510, lmapMaxCount(65536, 14 * 4096, 4096, 72, MAP_MAX_LEDS, 64));
    // a full file system
    TEST_ASSERT_EQUAL_UINT32(0, lmapMaxCount(65536, 65536, 4096, 0, MAP_MAX_LEDS));
    TEST_ASSERT_EQUAL_UINT32(0, lmapMaxCount(65536, 15 * 4096, 4096, 0, MAP_MAX_LEDS));
}

void test_lmap_room_large_file_system() {
    // nodemcuv2, d1_mini: 1,024,000 bytes in blocks of 8192; the map is limited by MAXLEDS, not by the room
    TEST_ASSERT_FALSE(lmapWritesInPlace(1024000));
    TEST_ASSERT_EQUAL_UINT32(1024, lmapMaxCount(1024000, 6 * 8192, 8192, 0, MAP_MAX_LEDS));
    TEST_ASSERT_EQUAL_UINT32(100, lmapMaxCount(1024000, 6 * 8192, 8192, 0, 100));
    // the old map stays until the new one has replaced it, so its blocks do not count
    TEST_ASSERT_EQUAL_UINT32(0, lmapMaxCount(1024000, 1024000 - 2 * 8192, 8192, 8208, MAP_MAX_LEDS, 64));
    TEST_ASSERT_EQUAL_UINT32(1022, lmapMaxCount(1024000, 1024000 - 3 * 8192, 8192, 8208, MAP_MAX_LEDS, 64));
    // esp32dev: 0x160000 bytes in blocks of 4096
    TEST_ASSERT_FALSE(lmapWritesInPlace(0x160000));
    TEST_ASSERT_EQUAL_UINT32(510, lmapMaxCount(0x160000, 0x160000 - 3 * 4096, 4096, 0, MAP_MAX_LEDS, 512));
    TEST_ASSERT_EQUAL_UINT32(1021, lmapMaxCount(0x160000, 0x160000 - 4 * 4096, 4096, 0, MAP_MAX_LEDS, 512));
    TEST_ASSERT_EQUAL_UINT32(1024, lmapMaxCount(0x160000, 0x160000 - 5 * 4096, 4096, 0, MAP_MAX_LEDS, 512));
    // the smaller file systems are written in place
    TEST_ASSERT_FALSE(lmapWritesInPlace(262144));
    TEST_ASSERT_TRUE(lmapWritesInPlace(262143));
}

// Whatever the room, the largest map it allows leaves the reserve free, and one LED more would not
void test_lmap_room_leaves_the_reserve() {
    const uint32_t blockSizes[] = { 4096, 8192 };
    for (uint32_t blockSize : blockSizes) {
        for (uint32_t freeBlocks = 0; freeBlocks <= 8; freeBlocks++) {
            uint32_t total = 64 * blockSize;
            uint32_t count = lmapMaxCount(total, total - freeBlocks * blockSize, blockSize, 0, MAP_MAX_LEDS);
            if (count == 0) {
                TEST_ASSERT_TRUE(freeBlocks <= LMAP_RESERVE_BLOCKS);
                continue;
            }
            uint32_t blocks = lfsFileBlocks(lmapFileSize(count), blockSize, 0);
            TEST_ASSERT_TRUE(blocks + LMAP_RESERVE_BLOCKS <= freeBlocks);
            if (count < MAP_MAX_LEDS) {
                TEST_ASSERT_TRUE(lfsFileBlocks(lmapFileSize(count + 1), blockSize, 0) + LMAP_RESERVE_BLOCKS > freeBlocks);
            }
        }
    }
}

void test_lmap_room_bad_numbers() {
    TEST_ASSERT_EQUAL_UINT32(0, lmapMaxCount(0, 0, 4096, 0, MAP_MAX_LEDS));         // not mounted
    TEST_ASSERT_EQUAL_UINT32(0, lmapMaxCount(1024000, 0, 0, 0, MAP_MAX_LEDS));      // no block size
    TEST_ASSERT_EQUAL_UINT32(0, lmapMaxCount(1024000, 2000000, 8192, 0, MAP_MAX_LEDS)); // more used than there is
}

int main(int argc, char **argv) {
    UNITY_BEGIN();
    RUN_TEST(test_color_from_code);
    RUN_TEST(test_color_interpolate_endpoints);
    RUN_TEST(test_color_fade_saturates_at_zero);
    RUN_TEST(test_color_add_saturates_at_255);
    RUN_TEST(test_color_brightness_scales);
    RUN_TEST(test_color_from_hex_valid);
    RUN_TEST(test_color_from_hex_invalid_keeps_color);
    RUN_TEST(test_color_diff);
    RUN_TEST(test_palette_endpoints);
    RUN_TEST(test_palette_middle_is_second_color);
    RUN_TEST(test_palette_cycle_wraps_to_first_color);
    RUN_TEST(test_palette_different_color_differs);
    RUN_TEST(test_enabled_count_counts_zero_bits);
    RUN_TEST(test_is_enabled_range);
    RUN_TEST(test_with_enabled_sets_and_clears);
    RUN_TEST(test_pick_skips_disabled_and_current);
    RUN_TEST(test_pick_returns_minus_one_without_candidates);
    RUN_TEST(test_pick_never_returns_start_animation);
    RUN_TEST(test_parse_time_of_day_valid);
    RUN_TEST(test_parse_time_of_day_invalid);
    RUN_TEST(test_format_time_of_day);
    RUN_TEST(test_daily_window_same_day);
    RUN_TEST(test_daily_window_crosses_midnight);
    RUN_TEST(test_daily_window_empty);
    RUN_TEST(test_b64_golden_ten_leds_all_lit);
    RUN_TEST(test_b64_known_texts);
    RUN_TEST(test_b64_round_trip_of_every_mask_size);
    RUN_TEST(test_b64_rejects_bad_characters);
    RUN_TEST(test_b64_rejects_truncated_text_and_wrong_padding);
    RUN_TEST(test_b64_output_bound);
    RUN_TEST(test_mask_bytes);
    RUN_TEST(test_mask_bit_order_is_lowest_bit_first);
    RUN_TEST(test_mask_of_wrong_length_is_detected);
    RUN_TEST(test_map_frame_time);
    RUN_TEST(test_lmap_header_valid);
    RUN_TEST(test_lmap_header_rejects_magic_and_version);
    RUN_TEST(test_lmap_header_rejects_count_and_record_size);
    RUN_TEST(test_lmap_header_rejects_truncated);
    RUN_TEST(test_lfs_blocks_capacity);
    RUN_TEST(test_lmap_room_small_file_system);
    RUN_TEST(test_lmap_room_large_file_system);
    RUN_TEST(test_lmap_room_leaves_the_reserve);
    RUN_TEST(test_lmap_room_bad_numbers);
    return UNITY_END();
}
