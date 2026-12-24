// Host-side unit tests (pio test -e native) for the Arduino-free parts of the firmware:
// color math, palette interpolation, enable masks, the random cycling choice, time-of-day helpers, the daily schedule
// and the formats of the LED mapping mode (base64 frame mask, map file header, room for the map),
// what the effects get of the LED map (positions of the LEDs, led_geometry.h),
// the math of the effects that draw by those positions (sweep.h, fire.h),
// the message with the colors painted on the web page (paint.h),
// and the copy of the settings and the map outside the file system (backup_codec.h).
#include <unity.h>
#include <math.h>
#include <string.h>
#include "color.h"
#include "palette.h"
#include "enable_mask.h"
#include "cycling.h"
#include "time_of_day.h"
#include "schedule.h"
#include "map_codec.h"
#include "led_geometry.h"
#include "sweep.h"
#include "fire.h"
#include "paint.h"
#include "backup_codec.h"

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

// the hard gradient of the static effect: one color per step, and the top of the range is not past the palette
void test_palette_step_stays_within_the_palette() {
    // the array is longer than the palette says: a step past the last color would show as white
    static Color colors[] = { 0xFF0000, 0x00FF00, 0x0000FF, 0xFFFFFF };
    for (int n = 1; n <= 3; n++) {
        Palette p = { n, colors };
        for (int level = 0; level <= 255; level++) {
            // the color it has always been, but for the level 255, which the old height table never reached
            int k = level < 255 ? level * n / 255 : n - 1;
            Color c = p.getPalStep((byte)level);
            TEST_ASSERT_EQUAL_UINT8(colors[k].r, c.r);
            TEST_ASSERT_EQUAL_UINT8(colors[k].g, c.g);
            TEST_ASSERT_EQUAL_UINT8(colors[k].b, c.b);
        }
    }
    // a few by hand, for three colors: the steps are 85 wide
    TEST_ASSERT_EQUAL_UINT8(255, pal.getPalStep(0).r);
    TEST_ASSERT_EQUAL_UINT8(255, pal.getPalStep(84).r);
    TEST_ASSERT_EQUAL_UINT8(255, pal.getPalStep(85).g);
    TEST_ASSERT_EQUAL_UINT8(255, pal.getPalStep(169).g);
    TEST_ASSERT_EQUAL_UINT8(255, pal.getPalStep(170).b);
    TEST_ASSERT_EQUAL_UINT8(255, pal.getPalStep(255).b);
}

void test_palette_different_color_differs() {
    Color c = pal.getDifferentColor(Color(0xFF0000));
    TEST_ASSERT_TRUE(c.colorDiff(Color(0xFF0000)) > 0);
}


// some palettes of src/palette.cpp, which is not built for the host
static Color stripeColors[] = {
    0xFF0000, 0x000000, 0xAB5500, 0x000000, 0xABAB00, 0x000000, 0x00FF00, 0x000000,
    0x00AB55, 0x000000, 0x0000FF, 0x000000, 0x5500AB, 0x000000, 0xAB0055, 0x000000
};
static Palette palStripes = { 16, stripeColors };
static Color twoColors[] = { 0x0057B8, 0xFFD700 };
static Palette palTwo = { 2, twoColors };
static Color fireColors[] = { 0x000000, 0x220000, 0x880000, 0xFF0000, 0xFF6600, 0xFFCC00 };
static Palette palFire = { 6, fireColors };

static bool sameColor(const Color& a, const Color& b) {
    return a.r == b.r && a.g == b.g && a.b == b.b;
}

void test_palette_cycle16_is_the_float_cycle_bit_for_bit() {
    Palette* palettes[] = { &pal, &palStripes, &palTwo, &palFire };
    for (Palette* p : palettes) {
        long differ = 0;
        for (long i = 0; i < 65536; i++) {
            if (!sameColor(p->getPalColorCycle16((uint16_t)i), p->getPalColorCycle((float)i / 65536.0f))) differ++;
        }
        TEST_ASSERT_EQUAL_INT(0, differ);
    }
}

void test_palette_cycle16_wraps_without_a_step() {
    // the end of the turn is next to its start: no channel jumps there more than anywhere else
    Palette* palettes[] = { &pal, &palStripes, &palTwo, &palFire };
    for (Palette* p : palettes) {
        Color first = p->getPalColorCycle16(0);
        Color last = p->getPalColorCycle16(65535);
        TEST_ASSERT_TRUE(sameColor(first, p->colors[0]));
        TEST_ASSERT_INT_WITHIN(1, first.r, last.r);
        TEST_ASSERT_INT_WITHIN(1, first.g, last.g);
        TEST_ASSERT_INT_WITHIN(1, first.b, last.b);
    }
    // a palette of a power of two colors has every color as it is at a whole place
    TEST_ASSERT_TRUE(sameColor(palTwo.colors[1], palTwo.getPalColorCycle16(32768)));
    TEST_ASSERT_TRUE(sameColor(palStripes.colors[5], palStripes.getPalColorCycle16(5 * 4096)));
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

void test_has_enabled_other_is_whether_pick_finds_one() {
    const uint16_t masks[] = { 0x0000, 0x03FE, 0x03DE, 0x3FFE, 0x3C00, 0x3FDE, 0xFFFF, 0x0020 };
    for (uint16_t mask : masks) {
        for (int exclude = -1; exclude < 14; exclude++) {
            nextRandom = 0;
            bool found = pickRandomEnabled(mask, 14, 1, 14, exclude, fakeRandom) >= 0;
            TEST_ASSERT_EQUAL(found, hasEnabledOther(mask, 14, 1, 14, exclude));
        }
    }
    // the start animation (0) is outside the range: enabled or not, it is no candidate
    TEST_ASSERT_FALSE(hasEnabledOther(0x3FFE, 14, 1, 14, -1));
    // a single candidate is one for everything but itself
    TEST_ASSERT_TRUE(hasEnabledOther(0x3FDE, 14, 1, 14, 0));
    TEST_ASSERT_FALSE(hasEnabledOther(0x3FDE, 14, 1, 14, 5));
}

void test_cycling_mask_skips_what_cannot_play() {
    const uint16_t noMap = 0x3C00; // the effects 10..13 wait for the LED map
    // the user has excluded 2 and 3: they stay out, and so do the four that cannot play
    TEST_ASSERT_EQUAL_HEX16(0x3C0C, cyclingMask(0x000C, noMap, 14, 1, 14, 5));
    // nothing cannot play: the mask of the user as it is
    TEST_ASSERT_EQUAL_HEX16(0x000C, cyclingMask(0x000C, 0, 14, 1, 14, 5));
    // only the effects by the map are left in cycling, and they can play
    TEST_ASSERT_EQUAL_HEX16(0x03FE, cyclingMask(0x03FE, 0, 14, 1, 14, 5));
    for (int n = 0; n < 4; n++) {
        nextRandom = n;
        int r = pickRandomEnabled(cyclingMask(0x03FE, 0, 14, 1, 14, 5), 14, 1, 14, -1, fakeRandom);
        TEST_ASSERT_TRUE(r >= 10 && r <= 13);
    }
}

void test_cycling_mask_leaves_the_stand_in_when_nothing_can_play() {
    const uint16_t noMap = 0x3C00;
    // only the effects by the map are left in cycling and the map is gone: the stand-in alone, though the
    // user has excluded it as well; nothing else of what the user has excluded comes back
    uint16_t mask = cyclingMask(0x03FE, noMap, 14, 1, 14, 5);
    for (int n = 0; n < 13; n++) {
        nextRandom = n;
        TEST_ASSERT_EQUAL_INT(5, pickRandomEnabled(mask, 14, 1, 14, -1, fakeRandom));
    }
    // and while it plays there is nothing to change it for
    TEST_ASSERT_FALSE(hasEnabledOther(mask, 14, 1, 14, 5));
    TEST_ASSERT_TRUE(hasEnabledOther(mask, 14, 1, 14, 0));
    // one effect that can play is enough for the stand-in not to be needed
    TEST_ASSERT_EQUAL_HEX16(0x3FFA, cyclingMask(0x03FA, noMap, 14, 1, 14, 5));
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

// ---------- Schedule ----------

static const uint16_t ALL_ANIMS = 0x7BFE, ALL_PALS = 0x07FF; // what there is: effects 1-9 and 11-14, palettes 0-10

static Schedule scheduleOf(int count, const int* starts) {
    Schedule s = {};
    s.count = (uint8_t)count;
    for (int i = 0; i < count; i++) {
        s.at[i].start = (int16_t)starts[i];
        s.at[i].on = true;
        s.at[i].brightness = (uint8_t)(10 * (i + 1));
    }
    return s;
}

void test_schedule_whole_day_is_one_interval() {
    const int starts[] = { 0 };
    Schedule s = scheduleOf(1, starts);
    TEST_ASSERT_EQUAL_INT(0, scheduleAt(s, 0));
    TEST_ASSERT_EQUAL_INT(0, scheduleAt(s, 23 * 60 + 59));
    TEST_ASSERT_EQUAL_INT(24 * 60, scheduleLength(s, 0));
}

void test_schedule_last_interval_goes_over_midnight() {
    const int starts[] = { 6 * 60 + 30, 21 * 60 + 15 };
    Schedule s = scheduleOf(2, starts);
    TEST_ASSERT_EQUAL_INT(1, scheduleAt(s, 0));
    TEST_ASSERT_EQUAL_INT(1, scheduleAt(s, 6 * 60 + 29));
    TEST_ASSERT_EQUAL_INT(0, scheduleAt(s, 6 * 60 + 30));
    TEST_ASSERT_EQUAL_INT(0, scheduleAt(s, 21 * 60 + 14));
    TEST_ASSERT_EQUAL_INT(1, scheduleAt(s, 21 * 60 + 15));
    TEST_ASSERT_EQUAL_INT(1, scheduleAt(s, 23 * 60 + 59));
    TEST_ASSERT_EQUAL_INT(6 * 60 + 30, scheduleEnd(s, 1));
    TEST_ASSERT_EQUAL_INT(9 * 60 + 15, scheduleLength(s, 1));
    TEST_ASSERT_EQUAL_INT(14 * 60 + 45, scheduleLength(s, 0));
}

void test_schedule_border_at_midnight() {
    const int starts[] = { 0, 12 * 60 };
    Schedule s = scheduleOf(2, starts);
    TEST_ASSERT_EQUAL_INT(0, scheduleAt(s, 0));
    TEST_ASSERT_EQUAL_INT(1, scheduleAt(s, 23 * 60 + 59));
    TEST_ASSERT_EQUAL_INT(12 * 60, scheduleLength(s, 1));
}

void test_schedule_five_borders_make_five_intervals() {
    const int starts[] = { 390, 540, 1020, 1260, 1410 };
    Schedule s = scheduleOf(5, starts);
    int minutes[5] = {0}, sum = 0;
    for (int m = 0; m < 24 * 60; m++) minutes[scheduleAt(s, m)]++;
    for (int i = 0; i < 5; i++) {
        TEST_ASSERT_EQUAL_INT(scheduleLength(s, i), minutes[i]);
        sum += minutes[i];
    }
    TEST_ASSERT_EQUAL_INT(24 * 60, sum);
}

void test_schedule_untimed_is_the_longest_interval_that_is_on() {
    const int starts[] = { 390, 540, 1020, 1260, 1410 }; // 150, 480, 240, 150, 420 minutes
    Schedule s = scheduleOf(5, starts);
    TEST_ASSERT_EQUAL_INT(1, scheduleUntimed(s));
    s.at[1].on = false;
    TEST_ASSERT_EQUAL_INT(4, scheduleUntimed(s));
    s.at[0].on = s.at[2].on = s.at[4].on = false;
    TEST_ASSERT_EQUAL_INT(3, scheduleUntimed(s));
    s.at[3].on = false;
    TEST_ASSERT_EQUAL_INT(1, scheduleUntimed(s));
}

void test_schedule_max_brightness() {
    const int starts[] = { 100, 200, 300 };
    Schedule s = scheduleOf(3, starts);
    TEST_ASSERT_EQUAL_INT(30, scheduleMaxBrightness(s));
    s.at[2].on = false;
    TEST_ASSERT_EQUAL_INT(20, scheduleMaxBrightness(s));
    s.at[0].on = s.at[1].on = false;
    TEST_ASSERT_EQUAL_INT(30, scheduleMaxBrightness(s));
}

void test_schedule_repair_leaves_a_right_one_alone() {
    const int starts[] = { 0, 540, 1439 };
    Schedule s = scheduleOf(3, starts);
    s.at[1].disabledAnims = 0xFFDF; // the stars alone
    s.at[1].disabledPals = 0x07FE;
    s.at[2].on = false;
    Schedule was = s;
    TEST_ASSERT_TRUE(scheduleRepair(s, ALL_ANIMS, ALL_PALS));
    TEST_ASSERT_EQUAL_INT(3, s.count);
    for (int i = 0; i < 3; i++) {
        TEST_ASSERT_EQUAL_INT(was.at[i].start, s.at[i].start);
        TEST_ASSERT_EQUAL_INT(was.at[i].on, s.at[i].on);
        TEST_ASSERT_EQUAL_INT(was.at[i].brightness, s.at[i].brightness);
        TEST_ASSERT_EQUAL_HEX16(was.at[i].disabledAnims, s.at[i].disabledAnims);
        TEST_ASSERT_EQUAL_HEX16(was.at[i].disabledPals, s.at[i].disabledPals);
    }
}

void test_schedule_repair_orders_and_drops() {
    const int starts[] = { 1260, -1, 360, 1260, 1440 };
    Schedule s = scheduleOf(5, starts);
    TEST_ASSERT_FALSE(scheduleRepair(s, ALL_ANIMS, ALL_PALS));
    TEST_ASSERT_EQUAL_INT(2, s.count);
    TEST_ASSERT_EQUAL_INT(360, s.at[0].start);
    TEST_ASSERT_EQUAL_INT(30, s.at[0].brightness);
    TEST_ASSERT_EQUAL_INT(1260, s.at[1].start);
    TEST_ASSERT_EQUAL_INT(10, s.at[1].brightness); // the first of the two
}

void test_schedule_repair_leaves_one_interval_at_least() {
    Schedule none = {};
    TEST_ASSERT_FALSE(scheduleRepair(none, ALL_ANIMS, ALL_PALS));
    TEST_ASSERT_EQUAL_INT(1, none.count);
    TEST_ASSERT_TRUE(none.at[0].on);
    TEST_ASSERT_TRUE(none.at[0].brightness > 0);

    const int starts[] = { -5, 2000 };
    Schedule s = scheduleOf(2, starts);
    TEST_ASSERT_FALSE(scheduleRepair(s, ALL_ANIMS, ALL_PALS));
    TEST_ASSERT_EQUAL_INT(1, s.count);
    TEST_ASSERT_EQUAL_INT(0, s.at[0].start);
    TEST_ASSERT_EQUAL_INT(10, s.at[0].brightness);

    // the start of the only interval means nothing
    const int single[] = { 600 };
    s = scheduleOf(1, single);
    TEST_ASSERT_TRUE(scheduleRepair(s, ALL_ANIMS, ALL_PALS));
    TEST_ASSERT_EQUAL_INT(0, s.at[0].start);
}

void test_schedule_repair_leaves_something_to_play() {
    const int starts[] = { 100, 200, 300 };
    Schedule s = scheduleOf(3, starts);
    s.at[0].disabledAnims = 0xFFFF;
    s.at[1].disabledAnims = 0x7BFE;  // the start animation and an effect there is none of are left
    s.at[2].disabledPals = 0xFFFF;
    s.at[2].brightness = 0;
    TEST_ASSERT_FALSE(scheduleRepair(s, ALL_ANIMS, ALL_PALS));
    TEST_ASSERT_EQUAL_HEX16(0, s.at[0].disabledAnims);
    TEST_ASSERT_EQUAL_HEX16(0, s.at[1].disabledAnims);
    TEST_ASSERT_EQUAL_HEX16(0, s.at[2].disabledPals);
    TEST_ASSERT_EQUAL_INT(1, s.at[2].brightness);
}

void test_schedule_of_the_night_mode() {
    ScheduleInterval day = {};
    day.disabledAnims = 0x0024;
    day.disabledPals = 0x0003;
    Schedule s = scheduleOfNight(day, 120, true, 21 * 60, 6 * 60, 5, 50);
    TEST_ASSERT_EQUAL_INT(2, s.count);
    TEST_ASSERT_EQUAL_INT(6 * 60, s.at[0].start);
    TEST_ASSERT_TRUE(s.at[0].on);
    TEST_ASSERT_EQUAL_INT(120, s.at[0].brightness);
    TEST_ASSERT_EQUAL_HEX16(0x0024, s.at[0].disabledAnims);
    TEST_ASSERT_EQUAL_INT(21 * 60, s.at[1].start);
    TEST_ASSERT_TRUE(s.at[1].on);
    TEST_ASSERT_EQUAL_INT(50, s.at[1].brightness);
    TEST_ASSERT_EQUAL_HEX16(0xFFDF, s.at[1].disabledAnims); // the stars, although excluded by day
    TEST_ASSERT_EQUAL_HEX16(0x0003, s.at[1].disabledPals);
    TEST_ASSERT_TRUE(scheduleRepair(s, ALL_ANIMS, ALL_PALS));

    // a night that does not go over midnight comes first
    s = scheduleOfNight(day, 120, true, 60, 6 * 60, 5, 50);
    TEST_ASSERT_EQUAL_INT(60, s.at[0].start);
    TEST_ASSERT_EQUAL_INT(50, s.at[0].brightness);
    TEST_ASSERT_EQUAL_INT(6 * 60, s.at[1].start);
    TEST_ASSERT_TRUE(scheduleRepair(s, ALL_ANIMS, ALL_PALS));
}

void test_schedule_of_no_night() {
    ScheduleInterval day = {};
    TEST_ASSERT_EQUAL_INT(1, scheduleOfNight(day, 120, false, 21 * 60, 6 * 60, 5, 50).count);
    TEST_ASSERT_EQUAL_INT(1, scheduleOfNight(day, 120, true, 600, 600, 5, 50).count);
}

void test_schedule_of_a_dark_night_is_off() {
    ScheduleInterval day = {};
    Schedule s = scheduleOfNight(day, 0, true, 21 * 60, 6 * 60, 5, 0);
    TEST_ASSERT_FALSE(s.at[0].on);
    TEST_ASSERT_FALSE(s.at[1].on);
    TEST_ASSERT_TRUE(scheduleRepair(s, ALL_ANIMS, ALL_PALS)); // the brightness for the hand is not 0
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
    TEST_ASSERT_EQUAL_UINT32(20452, lfsBlocksCapacity(5, 4096));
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

// ---------- positions of the LEDs for the effects (led_geometry.h) ----------

struct TestLed {
    int x, y, z;
    int quality;
};

// writes a map file of `count` LEDs to `file` (lmapFileSize(count) bytes); returns its size
static uint32_t makeMap(uint8_t* file, const TestLed* testLeds, unsigned count, uint8_t flags = LMAP_FLAG_Z_UP) {
    makeHeader(file, count, 8);
    file[5] = flags;
    for (unsigned i = 0; i < count; i++) {
        uint8_t* r = file + LMAP_HEADER_SIZE + i * LMAP_RECORD_SIZE;
        const int v[3] = { testLeds[i].x, testLeds[i].y, testLeds[i].z };
        for (int a = 0; a < 3; a++) {
            r[2 * a] = (uint8_t)(v[a] & 0xFF);
            r[2 * a + 1] = (uint8_t)((v[a] >> 8) & 0xFF);
        }
        r[6] = (uint8_t)testLeds[i].quality;
        r[7] = testLeds[i].quality > 0 ? 3 : 0;
    }
    return lmapFileSize(count);
}

// a file in memory as the source of geoLoad(); the read number `failAtRead` (from 1) and the later ones fail
struct MemSource {
    const uint8_t* data;
    uint32_t size;
    unsigned failAtRead;
    unsigned reads;

    bool read(uint32_t offset, uint8_t* to, size_t len) {
        reads++;
        if (failAtRead != 0 && reads >= failAtRead) return false;
        if (offset + len > size) return false;
        memcpy(to, data + offset, len);
        return true;
    }
};

static const char* loadMap(const uint8_t* file, uint32_t size, LedPos* out, int leds,
                           bool* axisFitted = nullptr, size_t bufLen = 64, unsigned failAtRead = 0) {
    uint8_t buf[256];
    MemSource source = { file, size, failAtRead, 0 };
    bool axis = false;
    const char* error = geoLoad(source, size, out, leds, buf, bufLen, axis);
    if (axisFitted != nullptr) *axisFitted = axis;
    return error;
}

static void assertPos(int x, int y, int z, int az, const LedPos& p) {
    TEST_ASSERT_EQUAL_INT(x, p.x);
    TEST_ASSERT_EQUAL_INT(y, p.y);
    TEST_ASSERT_EQUAL_INT(z, p.z);
    TEST_ASSERT_EQUAL_INT(az, p.az);
}

void test_lmap_record_fields() {
    // little-endian and signed, whatever the host is
    const uint8_t r[LMAP_RECORD_SIZE] = { 0xFF, 0x7F, 0x00, 0x80, 0xFE, 0xFF, 3, 5 };
    TEST_ASSERT_EQUAL_INT32(32767, lmapRecordCoord(r, 0));
    TEST_ASSERT_EQUAL_INT32(-32768, lmapRecordCoord(r, 1));
    TEST_ASSERT_EQUAL_INT32(-2, lmapRecordCoord(r, 2));
    TEST_ASSERT_EQUAL_UINT8(3, lmapRecordQuality(r));

    uint8_t h[LMAP_HEADER_SIZE];
    makeHeader(h, 10, 8);
    h[5] = LMAP_FLAG_Z_UP | LMAP_FLAG_Z_AXIS;
    TEST_ASSERT_EQUAL_HEX8(0x03, lmapHeaderFlags(h));
}

void test_geo_scale_rounds_to_nearest() {
    TEST_ASSERT_EQUAL_INT32(0, geoScale(0, 100));
    TEST_ASSERT_EQUAL_INT32(255, geoScale(100, 100));
    TEST_ASSERT_EQUAL_INT32(-255, geoScale(-100, 100));
    // halves go up, for either sign
    TEST_ASSERT_EQUAL_INT32(128, geoScale(50, 100));   // 127.5
    TEST_ASSERT_EQUAL_INT32(-127, geoScale(-50, 100)); // -127.5
    TEST_ASSERT_EQUAL_INT32(1, geoScale(1, 255));
    TEST_ASSERT_EQUAL_INT32(-1, geoScale(-1, 255));
    TEST_ASSERT_EQUAL_INT32(0, geoScale(49, 25500));   // 0.49
    TEST_ASSERT_EQUAL_INT32(0, geoScale(-50, 25500));  // -0.5
    TEST_ASSERT_EQUAL_INT32(-1, geoScale(-51, 25500)); // -0.51
    // the largest numbers a map file can give
    TEST_ASSERT_EQUAL_INT32(255, geoScale(65535, 65535));
    TEST_ASSERT_EQUAL_INT32(-127, geoScale(-32768, 65536)); // -127.5
    TEST_ASSERT_EQUAL_INT32(127, geoScale(32767, 65536));   // 127.496
}

void test_geo_azimuth_directions() {
    TEST_ASSERT_EQUAL_UINT8(0, geoAzimuth(100, 0));     // +X, to the right of a viewer at the front
    TEST_ASSERT_EQUAL_UINT8(64, geoAzimuth(0, 100));    // +Y, the back
    TEST_ASSERT_EQUAL_UINT8(128, geoAzimuth(-100, 0));  // -X
    TEST_ASSERT_EQUAL_UINT8(192, geoAzimuth(0, -100));  // -Y, the front
    TEST_ASSERT_EQUAL_UINT8(32, geoAzimuth(70, 70));
    TEST_ASSERT_EQUAL_UINT8(96, geoAzimuth(-70, 70));
    TEST_ASSERT_EQUAL_UINT8(160, geoAzimuth(-70, -70));
    TEST_ASSERT_EQUAL_UINT8(224, geoAzimuth(70, -70));
    // the two ends of the scale meet without a gap
    TEST_ASSERT_EQUAL_UINT8(0, geoAzimuth(1000, -1));
    TEST_ASSERT_EQUAL_UINT8(128, geoAzimuth(-1000, -1));
    TEST_ASSERT_EQUAL_UINT8(128, geoAzimuth(-1000, 1));
    // a point on the axis has no azimuth
    TEST_ASSERT_EQUAL_UINT8(0, geoAzimuth(0, 0));
    // the length does not matter
    TEST_ASSERT_EQUAL_UINT8(geoAzimuth(3, 4), geoAzimuth(24000, 32000));
}

void test_geo_azimuth_diff_takes_the_shorter_arc() {
    TEST_ASSERT_EQUAL_INT(0, geoAzimuthDiff(77, 77));
    TEST_ASSERT_EQUAL_INT(16, geoAzimuthDiff(26, 10));
    TEST_ASSERT_EQUAL_INT(-16, geoAzimuthDiff(10, 26));
    // across the end of the scale
    TEST_ASSERT_EQUAL_INT(16, geoAzimuthDiff(10, 250));
    TEST_ASSERT_EQUAL_INT(-16, geoAzimuthDiff(250, 10));
    TEST_ASSERT_EQUAL_INT(127, geoAzimuthDiff(127, 0));
    TEST_ASSERT_EQUAL_INT(-127, geoAzimuthDiff(0, 127));
    // the opposite side is half a turn away either way
    TEST_ASSERT_EQUAL_INT(-128, geoAzimuthDiff(128, 0));
    TEST_ASSERT_EQUAL_INT(-128, geoAzimuthDiff(0, 128));
}

void test_geo_band_profile() {
    TEST_ASSERT_EQUAL_UINT8(255, geoBand(0, 20));
    TEST_ASSERT_EQUAL_UINT8(128, geoBand(10, 20)); // 255 - 127
    TEST_ASSERT_EQUAL_UINT8(128, geoBand(-10, 20));
    TEST_ASSERT_EQUAL_UINT8(13, geoBand(19, 20));
    TEST_ASSERT_EQUAL_UINT8(0, geoBand(20, 20));
    TEST_ASSERT_EQUAL_UINT8(0, geoBand(-20, 20));
    TEST_ASSERT_EQUAL_UINT8(0, geoBand(1000, 20));
    TEST_ASSERT_EQUAL_UINT8(0, geoBand(0, 0));
    // it only falls from the middle to the edge
    for (int d = 1; d <= 20; d++) {
        TEST_ASSERT_TRUE(geoBand(d, 20) < geoBand(d - 1, 20));
    }
}

// A tree that is taller than it is wide: the height is the extent, so z runs from 0 to 255
void test_geo_tall_tree_positions() {
    const TestLed testLeds[] = {
        {      0,      0, -30000, 4 }, // the lowest, on the axis
        {  10000,      0,      0, 4 }, // to the right, at half the height
        {      0, -10000,      0, 4 }, // at the front
        {  -5000,   5000,  15000, 3 }, // back and left
        {      0,      0,  30000, 4 }, // the top
    };
    uint8_t file[LMAP_HEADER_SIZE + 5 * LMAP_RECORD_SIZE];
    uint32_t size = makeMap(file, testLeds, 5);
    LedPos pos[5];
    TEST_ASSERT_NULL(loadMap(file, size, pos, 5));

    // 60000 units of the file are 255 units here
    assertPos(128, 128, 0, 0, pos[0]);
    assertPos(171, 128, 128, 0, pos[1]);   // 42.5 and 127.5 round up
    assertPos(128, 86, 128, 192, pos[2]);  // -42.5 rounds up to -42
    assertPos(107, 149, 191, 96, pos[3]);  // -21.25, 21.25, 191.25; 135 degrees
    assertPos(128, 128, 255, 0, pos[4]);

    LedGeometry g;
    geoFinish(g, pos, 5, true, false);
    TEST_ASSERT_TRUE(g.mapped);
    TEST_ASSERT_FALSE(g.axisFitted);
    TEST_ASSERT_EQUAL_INT(5, g.count);
    TEST_ASSERT_EQUAL_UINT8(107, g.xMin);
    TEST_ASSERT_EQUAL_UINT8(171, g.xMax);
    TEST_ASSERT_EQUAL_UINT8(86, g.yMin);
    TEST_ASSERT_EQUAL_UINT8(149, g.yMax);
    TEST_ASSERT_EQUAL_UINT8(255, g.zMax);
    // the garland fills the whole scale of z, so its heights are its z
    for (int i = 0; i < 5; i++) {
        TEST_ASSERT_EQUAL_UINT8(pos[i].z, g.height(i));
    }
}

// A garland that is wider than it is tall (on a wall): the width is the extent, z stops short of 255,
// and height() still runs from 0 to 255
void test_geo_wide_garland_keeps_one_scale() {
    const TestLed testLeds[] = {
        { -32767, 0, -8000, 4 },
        {  32767, 0,  8000, 4 },
        {      0, 0,     0, 4 },
    };
    uint8_t file[LMAP_HEADER_SIZE + 3 * LMAP_RECORD_SIZE];
    uint32_t size = makeMap(file, testLeds, 3);
    LedPos pos[3];
    TEST_ASSERT_NULL(loadMap(file, size, pos, 3));

    // 65534 units of the file are 255 units here, along z as well
    assertPos(1, 128, 0, 128, pos[0]);
    assertPos(255, 128, 62, 0, pos[1]); // 128 + 127.5 does not fit and is cut to 255
    assertPos(128, 128, 31, 0, pos[2]);

    LedGeometry g;
    geoFinish(g, pos, 3, true, true);
    TEST_ASSERT_TRUE(g.axisFitted);
    TEST_ASSERT_EQUAL_UINT8(62, g.zMax);
    TEST_ASSERT_EQUAL_UINT8(0, g.height(0));
    TEST_ASSERT_EQUAL_UINT8(255, g.height(1));
    TEST_ASSERT_INT_WITHIN(1, 127, g.height(2)); // 127.5
}

// the width is twice the largest distance from the axis, along X or along Y, on either side of it
void test_geo_width_is_taken_from_the_farthest_side() {
    uint8_t file[LMAP_HEADER_SIZE + 3 * LMAP_RECORD_SIZE];
    LedPos pos[3];

    // the farthest LED is at -Y: the extent is 6000 units of the file
    const TestLed back[] = {
        {    0, -3000,   0, 4 },
        {  300,  1000, 600, 4 },
        { -200,     0, 300, 4 },
    };
    uint32_t size = makeMap(file, back, 3);
    TEST_ASSERT_NULL(loadMap(file, size, pos, 3));
    assertPos(128, 1, 0, 192, pos[0]);     // y -127.5
    assertPos(141, 171, 26, 52, pos[1]);   // x 12.75, y 42.5, z 25.5; 73.3 degrees
    assertPos(120, 128, 13, 128, pos[2]);  // x -8.5, z 12.75

    // at -X
    const TestLed left[] = {
        { -3000,   100,   0, 4 },
        {  1000, -2000, 600, 4 },
        {     0,     0,   0, 0 },
    };
    makeMap(file, left, 3);
    TEST_ASSERT_NULL(loadMap(file, size, pos, 3));
    TEST_ASSERT_EQUAL_INT(1, pos[0].x);    // -127.5
    TEST_ASSERT_EQUAL_INT(171, pos[1].x);  // 42.5
    TEST_ASSERT_EQUAL_INT(43, pos[1].y);   // -85
}

// every height from 0 to zMax maps onto 0..255 without a gap, the top exactly at 255
void test_geo_height_scale() {
    for (int zMax = 1; zMax <= 255; zMax++) {
        LedPos pos[256];
        for (int i = 0; i <= zMax; i++) {
            pos[i].x = pos[i].y = GEO_AXIS;
            pos[i].z = (uint8_t)i;
            pos[i].az = 0;
        }
        LedGeometry g;
        geoFinish(g, pos, zMax + 1, true, false);
        TEST_ASSERT_EQUAL_UINT8(zMax, g.zMax);
        TEST_ASSERT_EQUAL_UINT8(0, g.height(0));
        TEST_ASSERT_EQUAL_UINT8(255, g.height(zMax));
        for (int i = 1; i <= zMax; i++) {
            TEST_ASSERT_TRUE(g.height(i) >= g.height(i - 1));
            TEST_ASSERT_INT_WITHIN(1, i * 255 / zMax, g.height(i));
        }
    }
}

// all the LEDs at one height (a garland lying on a table): no height, and no division by zero
void test_geo_flat_garland_has_no_height() {
    const TestLed testLeds[] = { { -100, 0, 7, 4 }, { 100, 0, 7, 4 } };
    uint8_t file[LMAP_HEADER_SIZE + 2 * LMAP_RECORD_SIZE];
    uint32_t size = makeMap(file, testLeds, 2);
    LedPos pos[2];
    TEST_ASSERT_NULL(loadMap(file, size, pos, 2));
    assertPos(1, 128, 0, 128, pos[0]); // 128 - 127.5 rounds up to 1
    assertPos(255, 128, 0, 0, pos[1]);

    LedGeometry g;
    geoFinish(g, pos, 2, true, false);
    TEST_ASSERT_EQUAL_UINT8(0, g.zMax);
    TEST_ASSERT_EQUAL_UINT8(0, g.height(0));
    TEST_ASSERT_EQUAL_UINT8(0, g.height(1));
}

// the corners of what a map file can hold: nothing overflows
void test_geo_extreme_coordinates() {
    const TestLed testLeds[] = {
        { -32768,  32767, -32768, 4 },
        {  32767, -32768,  32767, 4 },
    };
    uint8_t file[LMAP_HEADER_SIZE + 2 * LMAP_RECORD_SIZE];
    uint32_t size = makeMap(file, testLeds, 2);
    LedPos pos[2];
    TEST_ASSERT_NULL(loadMap(file, size, pos, 2));
    // the extent is the width, 65536; the height is 65535
    assertPos(1, 255, 0, 96, pos[0]);
    assertPos(255, 1, 255, 224, pos[1]);
}

// LEDs without coordinates get a place between their neighbours along the wire; what their records hold
// is not looked at
void test_geo_leds_without_coordinates_are_placed_between_neighbours() {
    const TestLed testLeds[] = {
        {  30000,  30000,  30000, 0 },
        { -30000, -30000, -30000, 0 },
        { -20000,      0, -25500, 4 }, // A
        {  30000,  30000,  30000, 0 },
        {      0,      0,      0, 0 },
        {  30000, -30000,  30000, 0 },
        {  20000,      0,  25500, 4 }, // B
        { -30000,  30000, -30000, 0 },
    };
    uint8_t file[LMAP_HEADER_SIZE + 8 * LMAP_RECORD_SIZE];
    uint32_t size = makeMap(file, testLeds, 8);
    LedPos pos[8];
    TEST_ASSERT_NULL(loadMap(file, size, pos, 8));

    // the extent is the height of A and B alone, 51000: 200 units of the file are 1 unit here
    assertPos(28, 128, 0, 128, pos[2]);   // A
    assertPos(228, 128, 255, 0, pos[6]);  // B
    // before the first LED with coordinates: its place
    assertPos(28, 128, 0, 128, pos[0]);
    assertPos(28, 128, 0, 128, pos[1]);
    // between A and B: evenly along the straight line, the azimuth is that of the place
    assertPos(78, 128, 64, 128, pos[3]);  // z 63.75
    assertPos(128, 128, 128, 0, pos[4]);  // z 127.5; on the axis
    assertPos(178, 128, 191, 0, pos[5]);  // z 191.25
    // after the last one: its place
    assertPos(228, 128, 255, 0, pos[7]);
}

// The line between the neighbours has a depth as well. And the azimuth of a LED with coordinates is that of
// the file, which is finer than the positions: one that rounds onto the axis still has a direction.
void test_geo_placed_leds_follow_the_line_in_depth_too() {
    const TestLed testLeds[] = {
        { -20000, -10000, -25500, 4 }, // A
        {      1,      2,      3, 0 },
        {      4,      5,      6, 0 },
        {      7,      8,      9, 0 },
        {  20000,  10000,  25500, 4 }, // B
        {     90,     90,      0, 4 }, // 0.45 of a unit from the axis, at 45 degrees
        {      5,      5,      5, 0 },
    };
    uint8_t file[LMAP_HEADER_SIZE + 7 * LMAP_RECORD_SIZE];
    uint32_t size = makeMap(file, testLeds, 7);
    LedPos pos[7];
    TEST_ASSERT_NULL(loadMap(file, size, pos, 7));

    // the extent is the height, 51000: 200 units of the file are 1 unit here
    assertPos(28, 78, 0, 147, pos[0]);     // A: -153.4 degrees
    assertPos(228, 178, 255, 19, pos[4]);  // B: 26.6 degrees
    assertPos(78, 103, 64, 147, pos[1]);
    assertPos(128, 128, 128, 0, pos[2]);   // on the axis
    assertPos(178, 153, 191, 19, pos[3]);
    assertPos(128, 128, 128, 32, pos[5]);
    // after the last LED with coordinates: a copy of it, with its azimuth rather than that of the place
    assertPos(128, 128, 128, 32, pos[6]);
}

// The guess without a map is the height table the firmware has always had, so the effects that use the
// height look as before
void test_geo_cone_is_the_old_height_table() {
    const int counts[] = { 1, 2, 50, 200, 1024 };
    static LedPos pos[1024];
    for (int n : counts) {
        memset(pos, 0xEE, sizeof(pos));
        geoFillCone(pos, n);
        LedGeometry g;
        geoFinish(g, pos, n, false, true);
        TEST_ASSERT_FALSE(g.mapped);
        TEST_ASSERT_FALSE(g.axisFitted); // a guess has no fitted axis whatever it is told
        TEST_ASSERT_EQUAL_INT(n, g.count);
        TEST_ASSERT_EQUAL_UINT8(GEO_AXIS, g.xMin);
        TEST_ASSERT_EQUAL_UINT8(GEO_AXIS, g.xMax);
        TEST_ASSERT_EQUAL_UINT8(GEO_AXIS, g.yMin);
        TEST_ASSERT_EQUAL_UINT8(GEO_AXIS, g.yMax);
        TEST_ASSERT_EQUAL_UINT8(255, g.zMax);
        for (int i = 0; i < n; i++) {
            uint8_t old = (uint8_t)floorf(255.0 * (1.0 - sqrtf(1.0 - (float)i / (float)n)));
            TEST_ASSERT_EQUAL_UINT8(old, g.height(i));
            TEST_ASSERT_EQUAL_UINT8(GEO_AXIS, pos[i].x);
            TEST_ASSERT_EQUAL_UINT8(GEO_AXIS, pos[i].y);
            TEST_ASSERT_EQUAL_UINT8(0, pos[i].az);
        }
    }
    // a few values by hand, for 200 LEDs
    geoFillCone(pos, 200);
    LedGeometry g;
    geoFinish(g, pos, 200, false, false);
    TEST_ASSERT_EQUAL_UINT8(0, g.height(0));
    TEST_ASSERT_EQUAL_UINT8(74, g.height(100));  // 255 * (1 - sqrt(0.5)) = 74.7
    TEST_ASSERT_EQUAL_UINT8(236, g.height(199)); // 255 * (1 - sqrt(0.005)) = 236.97
}

void test_geo_load_tells_why_a_map_is_not_used() {
    const TestLed testLeds[] = {
        { -100, 0, -500, 4 }, { 100, 0, 0, 0 }, { 0, 100, 500, 3 }, { 0, 0, 0, 0 },
    };
    uint8_t file[LMAP_HEADER_SIZE + 5 * LMAP_RECORD_SIZE];
    uint32_t size = makeMap(file, testLeds, 4);
    LedPos pos[5];
    bool axis = true;
    TEST_ASSERT_NULL(loadMap(file, size, pos, 4, &axis));
    TEST_ASSERT_FALSE(axis);

    // a map of another strip
    TEST_ASSERT_EQUAL_STRING("count", loadMap(file, size, pos, 3));
    TEST_ASSERT_EQUAL_STRING("count", loadMap(file, size, pos, 5));
    // not the size the header gives
    TEST_ASSERT_EQUAL_STRING("format", loadMap(file, size - 1, pos, 4));
    TEST_ASSERT_EQUAL_STRING("format", loadMap(file, size + LMAP_RECORD_SIZE, pos, 4));
    TEST_ASSERT_EQUAL_STRING("format", loadMap(file, LMAP_HEADER_SIZE - 1, pos, 4));
    TEST_ASSERT_EQUAL_STRING("format", loadMap(file, 0, pos, 4));
    // working room that does not hold the header
    TEST_ASSERT_EQUAL_STRING("format", loadMap(file, size, pos, 4, nullptr, LMAP_HEADER_SIZE - 1));
    TEST_ASSERT_EQUAL_STRING("format", loadMap(file, size, pos, 0));

    uint8_t bad[sizeof(file)];
    memcpy(bad, file, sizeof(file));
    bad[0] = 'X';
    TEST_ASSERT_EQUAL_STRING("format", loadMap(bad, size, pos, 4));
    memcpy(bad, file, sizeof(file));
    bad[4] = 2; // a later version of the format
    TEST_ASSERT_EQUAL_STRING("format", loadMap(bad, size, pos, 4));

    // +Z is not said to be up: a height taken from such a map could be anything
    makeMap(bad, testLeds, 4, 0);
    TEST_ASSERT_EQUAL_STRING("up", loadMap(bad, size, pos, 4));
    makeMap(bad, testLeds, 4, LMAP_FLAG_Z_AXIS);
    TEST_ASSERT_EQUAL_STRING("up", loadMap(bad, size, pos, 4));
}

void test_geo_load_needs_two_leds_apart() {
    uint8_t file[LMAP_HEADER_SIZE + 3 * LMAP_RECORD_SIZE];
    LedPos pos[3];

    const TestLed none[] = { { 5, 5, 5, 0 }, { -5, 7, 9, 0 }, { 1, 2, 3, 0 } };
    uint32_t size = makeMap(file, none, 3);
    TEST_ASSERT_EQUAL_STRING("empty", loadMap(file, size, pos, 3));

    const TestLed one[] = { { 5, 5, 5, 0 }, { -5, 7, 9, 4 }, { 1, 2, 3, 0 } };
    makeMap(file, one, 3);
    TEST_ASSERT_EQUAL_STRING("empty", loadMap(file, size, pos, 3));

    // two on the axis at one height are one place
    const TestLed same[] = { { 0, 0, 9, 4 }, { 0, 0, 9, 3 }, { 100, 200, 300, 0 } };
    makeMap(file, same, 3);
    TEST_ASSERT_EQUAL_STRING("empty", loadMap(file, size, pos, 3));

    // and so are two aside of it
    const TestLed sameAside[] = { { 1000, -300, 55, 4 }, { 1000, -300, 55, 2 }, { 0, 0, 0, 0 } };
    makeMap(file, sameAside, 3);
    TEST_ASSERT_EQUAL_STRING("empty", loadMap(file, size, pos, 3));

    // one step along any axis makes two places
    const TestLed stepX[] = { { 1000, -300, 55, 4 }, { 1001, -300, 55, 4 }, { 0, 0, 0, 0 } };
    makeMap(file, stepX, 3);
    TEST_ASSERT_NULL(loadMap(file, size, pos, 3));
    const TestLed stepY[] = { { 1000, -300, 55, 4 }, { 1000, -299, 55, 4 }, { 0, 0, 0, 0 } };
    makeMap(file, stepY, 3);
    TEST_ASSERT_NULL(loadMap(file, size, pos, 3));
    const TestLed stepZ[] = { { 1000, -300, 55, 4 }, { 0, 0, 0, 0 }, { 1000, -300, 54, 4 } };
    makeMap(file, stepZ, 3);
    TEST_ASSERT_NULL(loadMap(file, size, pos, 3));

    const TestLed apart[] = { { 0, 0, 9, 4 }, { 0, 0, 10, 1 }, { 100, 200, 300, 0 } };
    makeMap(file, apart, 3);
    TEST_ASSERT_NULL(loadMap(file, size, pos, 3));
    assertPos(128, 128, 0, 0, pos[0]);
    assertPos(128, 128, 255, 0, pos[1]);
    assertPos(128, 128, 255, 0, pos[2]);
}

void test_geo_load_reports_a_failed_read() {
    TestLed testLeds[20];
    for (int i = 0; i < 20; i++) {
        testLeds[i] = { i * 100 - 1000, 500 - i * 50, i * 1000, 4 };
    }
    uint8_t file[LMAP_HEADER_SIZE + 20 * LMAP_RECORD_SIZE];
    uint32_t size = makeMap(file, testLeds, 20);
    LedPos pos[20];

    // with 64 bytes of working room: the header, then 3 reads for each of the two passes
    uint8_t buf[64];
    MemSource whole = { file, size, 0, 0 };
    bool axis = false;
    TEST_ASSERT_NULL(geoLoad(whole, size, pos, 20, buf, sizeof(buf), axis));
    TEST_ASSERT_EQUAL_UINT(7, whole.reads);

    for (unsigned failAt = 1; failAt <= 7; failAt++) {
        TEST_ASSERT_EQUAL_STRING("read", loadMap(file, size, pos, 20, nullptr, 64, failAt));
    }
    TEST_ASSERT_NULL(loadMap(file, size, pos, 20, nullptr, 64, 8));
}

// the size of the working room changes how the file is read, not what is read from it
void test_geo_load_is_the_same_through_any_buffer() {
    const int n = 37;
    TestLed testLeds[n];
    for (int i = 0; i < n; i++) {
        testLeds[i].x = (int)(rng() % 60001) - 30000;
        testLeds[i].y = (int)(rng() % 60001) - 30000;
        testLeds[i].z = (int)(rng() % 60001) - 30000;
        testLeds[i].quality = (i % 5 == 3 || i == 0 || i == n - 1) ? 0 : 1 + i % 4;
    }
    uint8_t file[LMAP_HEADER_SIZE + n * LMAP_RECORD_SIZE];
    uint32_t size = makeMap(file, testLeds, n, LMAP_FLAG_Z_UP | LMAP_FLAG_Z_AXIS);

    LedPos expected[n];
    bool axis = false;
    TEST_ASSERT_NULL(loadMap(file, size, expected, n, &axis, 256));
    TEST_ASSERT_TRUE(axis);

    const size_t sizes[] = { 16, 17, 24, 63, 64, 200 };
    for (size_t bufLen : sizes) {
        LedPos pos[n];
        memset(pos, 0xEE, sizeof(pos));
        TEST_ASSERT_NULL(loadMap(file, size, pos, n, nullptr, bufLen));
        TEST_ASSERT_EQUAL_MEMORY(expected, pos, sizeof(expected));
    }

    // and it is what the records say, one by one
    GeoBounds bounds;
    for (int i = 0; i < n; i++) geoBoundsAdd(bounds, file + lmapFileSize(i));
    TEST_ASSERT_TRUE(geoBoundsUsable(bounds));
    int32_t extent = geoExtent(bounds);
    for (int i = 0; i < n; i++) {
        if (testLeds[i].quality == 0) continue;
        LedPos p = geoQuantize(file + lmapFileSize(i), bounds.zMin, extent);
        TEST_ASSERT_EQUAL_MEMORY(&p, &expected[i], sizeof(p));
        TEST_ASSERT_INT_WITHIN(1, (testLeds[i].z - bounds.zMin) * 255 / extent, p.z);
    }
}

// ---------- the effects that draw by the positions of the LEDs (sweep.h) ----------

static const int TREE_LEDS = 120;

// A garland wound round a cone, `turns` turns of the wire from the foot to the top (negative: the other way),
// evenly by the height. The cone is 255 units tall and 120 wide at the foot.
static void makeTree(LedPos* pos, int n, float turns) {
    for (int i = 0; i < n; i++) {
        float h = (float)i / (float)(n - 1);
        float a = h * turns * 2.0f * 3.14159265f;
        float r = 60.0f * (1.0f - h);
        float x = r * cosf(a), y = r * sinf(a);
        pos[i].x = (uint8_t)(GEO_AXIS + (int)floorf(x + 0.5f));
        pos[i].y = (uint8_t)(GEO_AXIS + (int)floorf(y + 0.5f));
        pos[i].z = (uint8_t)floorf(h * 255.0f + 0.5f);
        pos[i].az = geoAzimuth((int32_t)floorf(x * 100.0f), (int32_t)floorf(y * 100.0f));
    }
}

static void assertAll(int expected, const int* field, int n) {
    for (int i = 0; i < n; i++) TEST_ASSERT_EQUAL_INT(expected, field[i]);
}

void test_sweep_rings_field_follows_the_height() {
    LedPos pos[TREE_LEDS];
    makeTree(pos, TREE_LEDS, 8);
    LedGeometry g;
    geoFinish(g, pos, TREE_LEDS, true, true);
    int field[TREE_LEDS];
    sweepField(g, SWEEP_RINGS, 0, field, TREE_LEDS);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(65535, field[TREE_LEDS - 1]); // the last unit of the period, not the first of the next
    for (int i = 1; i < TREE_LEDS; i++) TEST_ASSERT_TRUE(field[i] > field[i - 1]);
    // the twist is of the spin only
    int twisted[TREE_LEDS];
    sweepField(g, SWEEP_RINGS, 1, twisted, TREE_LEDS);
    TEST_ASSERT_EQUAL_MEMORY(field, twisted, sizeof(field));
}

void test_sweep_run_goes_by_the_height_only_where_there_is_one() {
    LedPos pos[TREE_LEDS];
    makeTree(pos, TREE_LEDS, 8);
    LedGeometry g;
    geoFinish(g, pos, TREE_LEDS, true, true);
    TEST_ASSERT_TRUE(sweepHasHeight(g));

    // the guess of a conic tree has heights as well, but nobody has measured them
    geoFillCone(pos, TREE_LEDS);
    geoFinish(g, pos, TREE_LEDS, false, false);
    TEST_ASSERT_FALSE(sweepHasHeight(g));

    // a level garland: its heights are the noise of the map
    LedPos level[] = { { 10, 128, 0, 128 }, { 90, 128, 3, 128 }, { 170, 128, 1, 0 }, { 250, 128, 7, 0 } };
    geoFinish(g, level, 4, true, false);
    TEST_ASSERT_FALSE(sweepHasHeight(g));
}

void test_sweep_wire_field_draws_as_the_run_always_did() {
    // the run without a map used to walk the palette in floating point, wrapping at 256
    const int n = 300;
    static int field[n];
    static Color out[n];
    const int incs[] = { 1, 3, 8, -1, -5, -8 };
    for (int inc : incs) {
        for (int pos = 0; pos < 256; pos += 51) {
            sweepWireField(inc, field, n);
            sweepPalette(field, n, (uint16_t)-(pos * 256), palStripes, out);
            int p = pos;
            for (int i = 0; i < n; i++) {
                TEST_ASSERT_TRUE(sameColor(palStripes.getPalColorCycle((float)p / 256), out[i]));
                p += inc;
                if (p >= 256) p -= 256;
                else if (p < 0) p += 256;
            }
        }
    }
}

void test_sweep_wave_field_follows_x() {
    // the box is not about the axis: the places are counted from its own left edge
    LedPos pos[] = { { 40, 128, 0, 128 }, { 90, 130, 50, 128 }, { 140, 126, 100, 0 }, { 240, 128, 30, 0 } };
    LedGeometry g;
    geoFinish(g, pos, 4, true, false);
    int field[4];
    sweepField(g, SWEEP_WAVE, 1, field, 4);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(50 * 65535 / 200, field[1]);
    TEST_ASSERT_EQUAL_INT(100 * 65535 / 200, field[2]);
    TEST_ASSERT_EQUAL_INT(65535, field[3]);
}

void test_sweep_spin_field_goes_round_without_a_seam() {
    LedPos pos[] = {
        // round the axis at one height
        { 200, 128, 100, 0 }, { 128, 200, 100, 64 }, { 56, 128, 100, 128 }, { 128, 56, 100, 192 },
        // on both sides of the seam of the azimuth
        { 199, 126, 100, 255 }, { 199, 130, 100, 1 },
        // the foot and the top, on the axis
        { 128, 128, 0, 0 }, { 128, 128, 200, 0 },
    };
    const int n = 8;
    LedGeometry g;
    geoFinish(g, pos, n, true, true);
    int field[n];
    sweepField(g, SWEEP_SPIN, 0, field, n);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(16384, field[1]);
    TEST_ASSERT_EQUAL_INT(32768, field[2]);
    TEST_ASSERT_EQUAL_INT(49152, field[3]);
    // a step of the azimuth is the same step of the place on both sides of the seam, once the period wraps
    TEST_ASSERT_EQUAL_UINT16(256, (uint16_t)(field[0] - field[4]));
    TEST_ASSERT_EQUAL_UINT16(256, (uint16_t)(field[5] - field[0]));
    // ...and so of the colour: a sixteenth of the way between two colours of this palette
    Color out[n];
    sweepPalette(field, n, 12345, palStripes, out);
    TEST_ASSERT_TRUE(out[4].colorDiff(out[0]) <= 3 * 16);
    TEST_ASSERT_TRUE(out[0].colorDiff(out[5]) <= 3 * 16);

    // twisted: the top is a whole period away from the foot, one way or the other
    sweepField(g, SWEEP_SPIN, 1, field, n);
    TEST_ASSERT_EQUAL_INT(0, field[6]);
    TEST_ASSERT_EQUAL_INT(65535, field[7]);
    TEST_ASSERT_EQUAL_INT(16384 + g.height(1) * 257, field[1]);
    sweepField(g, SWEEP_SPIN, -1, field, n);
    TEST_ASSERT_EQUAL_INT(-65535, field[7]);
    TEST_ASSERT_EQUAL_INT(16384 - g.height(1) * 257, field[1]);
}

void test_sweep_garland_without_an_extent_changes_as_one() {
    int field[4];
    LedGeometry g;

    // all the LEDs at one height, as a map has it: with a little noise. Nothing to lay the rings along
    LedPos level[] = { { 10, 128, 0, 128 }, { 90, 128, 3, 128 }, { 170, 128, 1, 0 }, { 250, 128, 7, 0 } };
    geoFinish(g, level, 4, true, false);
    sweepField(g, SWEEP_RINGS, 0, field, 4);
    assertAll(0, field, 4);
    sweepRiseField(g, 2, field, 4);
    assertAll(0, field, 4);

    // an upright line: nothing to lay the wave across
    LedPos upright[] = { { 128, 128, 0, 0 }, { 131, 127, 80, 0 }, { 126, 129, 170, 128 }, { 128, 128, 255, 0 } };
    geoFinish(g, upright, 4, true, false);
    sweepField(g, SWEEP_WAVE, 0, field, 4);
    assertAll(0, field, 4);

    // every extent is exactly zero (a map of LEDs in one place is not used, but the effects must not rely
    // on that): nothing is divided by an extent
    LedPos point[] = { { 128, 128, 0, 0 }, { 128, 128, 0, 0 }, { 128, 128, 0, 0 }, { 128, 128, 0, 0 } };
    geoFinish(g, point, 4, true, false);
    TEST_ASSERT_EQUAL_UINT8(0, g.zMax);
    const SweepKind kinds[] = { SWEEP_RINGS, SWEEP_WAVE, SWEEP_SPIN };
    for (SweepKind kind : kinds) {
        for (int twist = -1; twist <= 1; twist++) {
            sweepField(g, kind, twist, field, 4);
            assertAll(0, field, 4);
        }
    }
    sweepRiseField(g, 1, field, 4);
    assertAll(0, field, 4);
    TEST_ASSERT_EQUAL_INT(1, sweepRiseRings(g));
}

void test_sweep_spin_on_a_wall_turns_in_its_plane() {
    // A wall 200 wide and 100 tall, without depth. About the axis of the garland it has two azimuths, one
    // for each half; in its own plane, about its middle, it has them all
    LedPos wall[] = {
        { 228, 128, 50, 0 },   // the middle of the right edge
        { 128, 128, 100, 0 },  // the middle of the top
        { 28, 128, 50, 128 },  // the middle of the left edge
        { 128, 128, 0, 0 },    // the middle of the bottom
        { 228, 128, 100, 0 },  // the upper right corner: in units of the box half way from the right to the top
    };
    LedGeometry g;
    geoFinish(g, wall, 5, true, false);
    int field[5];
    for (int twist = -1; twist <= 1; twist++) { // a wall is not twisted
        sweepField(g, SWEEP_SPIN, twist, field, 5);
        TEST_ASSERT_EQUAL_INT(0, field[0]);
        TEST_ASSERT_EQUAL_INT(64 * 256, field[1]);
        TEST_ASSERT_EQUAL_INT(128 * 256, field[2]);
        TEST_ASSERT_EQUAL_INT(192 * 256, field[3]);
        TEST_ASSERT_EQUAL_INT(32 * 256, field[4]);
    }

    // the same wall seen from its edge: it goes along y
    LedPos edge[] = { { 128, 228, 50, 64 }, { 128, 128, 100, 0 }, { 128, 28, 50, 192 }, { 128, 128, 0, 0 } };
    geoFinish(g, edge, 4, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 4);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(64 * 256, field[1]);
    TEST_ASSERT_EQUAL_INT(128 * 256, field[2]);
    TEST_ASSERT_EQUAL_INT(192 * 256, field[3]);
}

void test_sweep_spin_on_a_line_goes_along_it() {
    int field[3];
    LedGeometry g;
    // an upright line: next to the axis the azimuth is noise, the palette goes up the line whatever the twist
    LedPos upright[] = { { 128, 128, 0, 0 }, { 130, 127, 128, 200 }, { 127, 129, 255, 90 } };
    geoFinish(g, upright, 3, true, false);
    for (int twist = -1; twist <= 1; twist++) {
        sweepField(g, SWEEP_SPIN, twist, field, 3);
        TEST_ASSERT_EQUAL_INT(0, field[0]);
        TEST_ASSERT_EQUAL_INT(128 * 257, field[1]);
        TEST_ASSERT_EQUAL_INT(65535, field[2]);
    }
    // a level line: the palette goes along it, as the wave does
    LedPos level[] = { { 8, 128, 2, 128 }, { 128, 129, 0, 0 }, { 248, 127, 3, 0 } };
    geoFinish(g, level, 3, true, false);
    sweepField(g, SWEEP_SPIN, 1, field, 3);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(120 * 65535 / 240, field[1]);
    TEST_ASSERT_EQUAL_INT(65535, field[2]);
}

// A wall of 10 columns and 8 rows, 200 wide and 100 tall, turned by `yaw` degrees about the upright axis:
// at 0 it faces the front of the map
static void makeWall(LedPos* pos, float yaw) {
    const float c = cosf(yaw * 3.14159265f / 180.0f), s = sinf(yaw * 3.14159265f / 180.0f);
    for (int row = 0; row < 8; row++) {
        for (int col = 0; col < 10; col++) {
            float u = -100.0f + col * (200.0f / 9.0f);
            float x = u * c, y = u * s;
            LedPos& p = pos[row * 10 + col];
            p.x = (uint8_t)(GEO_AXIS + (int)floorf(x + 0.5f));
            p.y = (uint8_t)(GEO_AXIS + (int)floorf(y + 0.5f));
            p.z = (uint8_t)floorf(row * (100.0f / 7.0f) + 0.5f);
            p.az = geoAzimuth((int32_t)floorf(x * 100.0f), (int32_t)floorf(y * 100.0f));
        }
    }
}

void test_sweep_spin_on_a_turned_wall_turns_in_its_plane() {
    // The front of the map is the first view of the mapping, which need not face the wall. Whatever angle
    // the wall stands at, it turns in its plane as it does facing the front; about the axis it would have
    // two azimuths, one for each half
    LedPos front[80], turned[80];
    makeWall(front, 0);
    LedGeometry g;
    geoFinish(g, front, 80, true, false);
    int expected[80], field[80];
    sweepField(g, SWEEP_SPIN, 0, expected, 80);
    const float yaws[] = { 10, 20, 30, 45, 60, 80, 90, 125 };
    for (float yaw : yaws) {
        makeWall(turned, yaw);
        geoFinish(g, turned, 80, true, false);
        sweepField(g, SWEEP_SPIN, 1, field, 80);
        for (int i = 0; i < 80; i++) {
            // the positions are rounded to whole units after the turn
            TEST_ASSERT_INT_WITHIN(3 * 256, 0, (int16_t)(uint16_t)(field[i] - expected[i]));
        }
    }
    // turned by more than 135 degrees, it is the front wall seen from behind: its columns go the other way
    makeWall(turned, 150);
    geoFinish(g, turned, 80, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 80);
    for (int row = 0; row < 8; row++) {
        for (int col = 0; col < 10; col++) {
            int16_t d = (int16_t)(uint16_t)(field[row * 10 + col] - expected[row * 10 + 9 - col]);
            TEST_ASSERT_INT_WITHIN(3 * 256, 0, d);
        }
    }
}

void test_sweep_spin_on_a_slanted_or_sagging_line_goes_along_it() {
    const int n = 21;
    LedPos pos[n];
    int field[n];
    LedGeometry g;
    // a straight line that climbs 30 degrees, as along a banister
    for (int i = 0; i < n; i++) pos[i] = { (uint8_t)(28 + i * 10), 128, (uint8_t)floorf(i * 5.77f + 0.5f), 0 };
    geoFinish(g, pos, n, true, false);
    sweepField(g, SWEEP_SPIN, 1, field, n);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(65535, field[n - 1]);
    for (int i = 1; i < n; i++) TEST_ASSERT_TRUE(field[i] > field[i - 1]);
    // the same banister seen at 60 degrees to the front of the map
    for (int i = 0; i < n; i++) {
        float t = (i - 10) * 10.0f;
        pos[i] = { (uint8_t)(128 + (int)floorf(t * 0.5f + 0.5f)), (uint8_t)(128 + (int)floorf(t * 0.8660254f + 0.5f)),
                   (uint8_t)floorf(i * 5.77f + 0.5f), 0 };
    }
    geoFinish(g, pos, n, true, false);
    sweepField(g, SWEEP_SPIN, 1, field, n);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(65535, field[n - 1]);
    for (int i = 1; i < n; i++) TEST_ASSERT_TRUE(field[i] > field[i - 1]);
    // one that falls 50 degrees to the right: closer to upright than to level, so the palette goes up it
    for (int i = 0; i < n; i++) pos[i] = { (uint8_t)(60 + i * 8), 128, (uint8_t)floorf((20 - i) * 9.534f + 0.5f), 0 };
    geoFinish(g, pos, n, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, n);
    TEST_ASSERT_EQUAL_INT(0, field[n - 1]); // the lower end, on the right
    TEST_ASSERT_EQUAL_INT(65535, field[0]);
    // a level line that sags between its hooks by 16% of its length
    for (int i = 0; i < n; i++) {
        float t = (float)i / (n - 1) * 2.0f - 1.0f;
        pos[i] = { (uint8_t)(28 + i * 10), (uint8_t)(127 + i % 3), (uint8_t)floorf(32.0f * t * t + 0.5f), 0 };
    }
    geoFinish(g, pos, n, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, n);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    for (int i = 1; i < n; i++) TEST_ASSERT_TRUE(field[i] > field[i - 1]);
    // an upright line on a wall that sways 30 units from side to side: the palette goes up
    for (int i = 0; i < n; i++) {
        pos[i] = { (uint8_t)(128 + (int)floorf(15.0f * sinf(i * 0.9f) + 0.5f)), 128, (uint8_t)(i * 12), 0 };
    }
    geoFinish(g, pos, n, true, false);
    sweepField(g, SWEEP_SPIN, -1, field, n);
    for (int i = 1; i < n; i++) TEST_ASSERT_TRUE(field[i] > field[i - 1]);
}

void test_sweep_spin_on_a_long_wall_turns_round_its_middle() {
    // A curtain 240 wide and 60 tall, four rows. In units of the box its corners are half way between its
    // sides, as those of a square wall are: the colours go round its middle evenly, not in two halves
    LedPos pos[40];
    for (int row = 0; row < 4; row++) {
        for (int col = 0; col < 10; col++) {
            pos[row * 10 + col] = { (uint8_t)(8 + col * 240 / 9), 128, (uint8_t)(row * 20), 0 };
        }
    }
    LedGeometry g;
    geoFinish(g, pos, 40, true, false);
    int field[40];
    sweepField(g, SWEEP_SPIN, 0, field, 40);
    TEST_ASSERT_EQUAL_INT(224 * 256, field[9]);  // the lower right corner
    TEST_ASSERT_EQUAL_INT(160 * 256, field[0]);  // the lower left
    TEST_ASSERT_EQUAL_INT(32 * 256, field[39]);  // the upper right
    TEST_ASSERT_EQUAL_INT(96 * 256, field[30]);  // the upper left
    // and every sixteenth of the period has some of the LEDs
    int used = 0;
    for (int s = 0; s < 16; s++) {
        bool any = false;
        for (int i = 0; i < 40; i++) any = any || (field[i] >> 12) == s;
        if (any) used++;
    }
    TEST_ASSERT_EQUAL_INT(16, used);
}

void test_sweep_extents_at_the_noise_of_the_map() {
    LedGeometry g;
    int field[6];
    // a height of 19 is noise, 20 is a height
    LedPos z19[] = { { 28, 128, 0, 128 }, { 228, 128, 19, 0 } };
    geoFinish(g, z19, 2, true, false);
    sweepField(g, SWEEP_RINGS, 0, field, 2);
    TEST_ASSERT_EQUAL_INT(0, field[1]);
    sweepField(g, SWEEP_SPIN, 0, field, 2);
    TEST_ASSERT_EQUAL_INT(65535, field[1]); // a level line
    LedPos z20[] = { { 28, 128, 0, 128 }, { 228, 128, 20, 0 } };
    geoFinish(g, z20, 2, true, false);
    sweepField(g, SWEEP_RINGS, 0, field, 2);
    TEST_ASSERT_EQUAL_INT(65535, field[1]);
    sweepField(g, SWEEP_SPIN, 0, field, 2);
    TEST_ASSERT_EQUAL_INT(65535, field[1]); // a slanted line
    // so is a width
    LedPos x19[] = { { 128, 128, 0, 0 }, { 147, 128, 255, 0 } };
    geoFinish(g, x19, 2, true, false);
    sweepField(g, SWEEP_WAVE, 0, field, 2);
    TEST_ASSERT_EQUAL_INT(0, field[1]);
    sweepField(g, SWEEP_SPIN, 0, field, 2);
    TEST_ASSERT_EQUAL_INT(65535, field[1]); // an upright line
    LedPos x20[] = { { 128, 128, 0, 0 }, { 148, 128, 255, 0 } };
    geoFinish(g, x20, 2, true, false);
    sweepField(g, SWEEP_WAVE, 0, field, 2);
    TEST_ASSERT_EQUAL_INT(65535, field[1]);

    // seen from above, the spin needs LEDs 20 apart too: below that a garland is an upright line, by the
    // height; at 20 a line that bends goes along the bend
    LedPos bent[] = { { 128, 128, 0, 0 }, { 148, 128, 128, 0 }, { 148, 128, 255, 0 } };
    geoFinish(g, bent, 3, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 3);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(65535, field[2]);
    TEST_ASSERT_NOT_EQUAL(128 * 257, field[1]);
    bent[1].x = bent[2].x = 147;
    geoFinish(g, bent, 3, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 3);
    TEST_ASSERT_EQUAL_INT(128 * 257, field[1]);
    // seen at an angle, 19.9 apart is 20
    bent[1].y = bent[2].y = 134;
    geoFinish(g, bent, 3, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 3);
    TEST_ASSERT_NOT_EQUAL(128 * 257, field[1]);
    bent[1].x = bent[2].x = 146; // 19.0
    geoFinish(g, bent, 3, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 3);
    TEST_ASSERT_EQUAL_INT(128 * 257, field[1]);
    // a box 60 wide is a wall from a height of 20, a level line below it
    LedPos box[] = { { 98, 128, 0, 0 }, { 158, 128, 0, 0 }, { 98, 128, 20, 0 }, { 158, 128, 20, 0 } };
    geoFinish(g, box, 4, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 4);
    TEST_ASSERT_EQUAL_INT(32 * 256, field[3]); // the upper right corner in the plane of the wall
    box[2].z = box[3].z = 19;
    geoFinish(g, box, 4, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 4);
    TEST_ASSERT_EQUAL_INT(65535, field[3]);    // the right end of the line

    // A wall spreads across less than a quarter as far as along it (the standard deviations about its
    // middle): with its corners 100 to either side of the middle, two LEDs 35 in front of it and behind it
    // leave it a wall, 36 make it a volume
    LedPos wall[] = {
        { 28, 128, 0, 128 }, { 228, 128, 0, 0 }, { 28, 128, 100, 128 }, { 228, 128, 100, 0 },
        { 128, 93, 50, 192 }, { 128, 163, 50, 64 },
    };
    geoFinish(g, wall, 6, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 6);
    TEST_ASSERT_EQUAL_INT(32 * 256, field[3]); // the upper right corner in the plane of the wall
    wall[4].y = 92;
    wall[5].y = 164;
    geoFinish(g, wall, 6, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 6);
    TEST_ASSERT_EQUAL_INT(0, field[3]);        // its azimuth about the axis

    // In the plane of a wall a line spreads across less than a quarter as far as along it: a line that sags
    // by 45 between hooks 200 apart is a line (the sums of squares are 16.9 times apart), by 47 a wall (15.5)
    const int n = 21;
    LedPos sag[n];
    int along[n];
    for (int depth = 45; depth <= 47; depth += 2) {
        for (int i = 0; i < n; i++) {
            float t = (i - 10) / 10.0f;
            sag[i] = { (uint8_t)(28 + i * 10), 128, (uint8_t)floorf(depth * t * t + 0.5f), 0 };
        }
        geoFinish(g, sag, n, true, false);
        sweepField(g, SWEEP_SPIN, 0, along, n);
        if (depth == 45) {
            for (int i = 1; i < n; i++) TEST_ASSERT_TRUE(along[i] > along[i - 1]);
        } else {
            TEST_ASSERT_EQUAL_INT(96 * 256, along[0]); // the upper left end: in units of the box, a corner
        }
    }
}

void test_sweep_spread_finds_the_main_direction() {
    // points along 30 degrees: sums of squares 1000 along, none across
    SweepSpread s = sweepSpread(750.0f, 250.0f, 433.0127f);
    TEST_ASSERT_FLOAT_WITHIN(1e-4f, 0.8660254f, s.cu);
    TEST_ASSERT_FLOAT_WITHIN(1e-4f, 0.5f, s.cv);
    TEST_ASSERT_FLOAT_WITHIN(0.01f, 1000.0f, s.along);
    TEST_ASSERT_FLOAT_WITHIN(0.01f, 0.0f, s.across);
    // 1000 along 120 degrees and 100 across: closer to v than to u, so it points to +v
    s = sweepSpread(325.0f, 775.0f, -389.7114f);
    TEST_ASSERT_FLOAT_WITHIN(1e-4f, -0.5f, s.cu);
    TEST_ASSERT_FLOAT_WITHIN(1e-4f, 0.8660254f, s.cv);
    TEST_ASSERT_FLOAT_WITHIN(0.01f, 1000.0f, s.along);
    TEST_ASSERT_FLOAT_WITHIN(0.01f, 100.0f, s.across);
    // along -30 degrees: closer to u, so to +u (and to -v)
    s = sweepSpread(750.0f, 250.0f, -433.0127f);
    TEST_ASSERT_FLOAT_WITHIN(1e-4f, 0.8660254f, s.cu);
    TEST_ASSERT_FLOAT_WITHIN(1e-4f, -0.5f, s.cv);
    // exactly between +u and -v: to +u and -v
    s = sweepSpread(500.0f, 500.0f, -500.0f);
    TEST_ASSERT_FLOAT_WITHIN(1e-6f, 0.70710678f, s.cu);
    TEST_ASSERT_FLOAT_WITHIN(1e-6f, -0.70710678f, s.cv);
    // the same spread every way, or none: a direction all the same
    s = sweepSpread(500.0f, 500.0f, 0.0f);
    TEST_ASSERT_EQUAL_FLOAT(1.0f, s.cu);
    TEST_ASSERT_EQUAL_FLOAT(0.0f, s.cv);
    TEST_ASSERT_EQUAL_FLOAT(500.0f, s.across);
    s = sweepSpread(0.0f, 0.0f, 0.0f);
    TEST_ASSERT_EQUAL_FLOAT(1.0f, s.cu);
    // two spreads one float apart and no product: a direction, not a NaN (adding half the difference to d
    // the other way round would cancel to 0)
    s = sweepSpread(33554436.0f, 33554432.0f, 0.0f);
    TEST_ASSERT_EQUAL_FLOAT(1.0f, s.cu);
    TEST_ASSERT_EQUAL_FLOAT(0.0f, s.cv);
    s = sweepSpread(33554432.0f, 33554436.0f, 0.0f);
    TEST_ASSERT_EQUAL_FLOAT(0.0f, s.cu);
    TEST_ASSERT_EQUAL_FLOAT(1.0f, s.cv);

    // a level line exactly between the right and the front: the palette goes towards the right
    LedPos diag[] = { { 78, 178, 0, 0 }, { 128, 128, 0, 0 }, { 178, 78, 0, 0 } };
    LedGeometry g;
    geoFinish(g, diag, 3, true, false);
    int field[3];
    sweepField(g, SWEEP_SPIN, 0, field, 3);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(65535, field[2]);
}

void test_sweep_spin_tells_a_leaning_line_from_a_slim_tree() {
    LedGeometry g;
    int field[121];
    // an upright line that leans 5 degrees, its map 4 units off to either side: seen from above, its lean
    // and its noise are about as large, but it is far thinner than it is long, and the palette goes up it.
    // Its azimuths about the axis it runs next to are noise
    LedPos line[21];
    for (int i = 0; i < 21; i++) {
        line[i] = { (uint8_t)(128 + (int)floorf(i * 1.1f + 0.5f)), (uint8_t)(128 + 4 * (i % 3 - 1)), (uint8_t)(i * 12),
                    (uint8_t)(i * 97) };
    }
    geoFinish(g, line, 21, true, false);
    sweepField(g, SWEEP_SPIN, 1, field, 21);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(65535, field[20]);
    for (int i = 1; i < 21; i++) TEST_ASSERT_TRUE(field[i] > field[i - 1]);
    // The bound is a standard deviation a sixteenth of the one along it, across the upright plane through
    // it and in that plane. 6 units to either side across it are beyond it: the azimuth
    for (int i = 0; i < 21; i++) line[i].y = (uint8_t)(128 + 6 * (i % 3 - 1));
    geoFinish(g, line, 21, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 21);
    for (int i = 0; i < 21; i++) TEST_ASSERT_EQUAL_INT(line[i].az * 256, field[i]);
    // 3 units back and forth along the lean, with the 4 across, are within it; 5 are not
    for (int wobble = 3; wobble <= 5; wobble += 2) {
        for (int i = 0; i < 21; i++) {
            line[i].x = (uint8_t)(128 + (int)floorf(i * 1.1f + 0.5f) + wobble * ((i % 2) * 2 - 1));
            line[i].y = (uint8_t)(128 + 4 * (i % 3 - 1));
        }
        geoFinish(g, line, 21, true, false);
        sweepField(g, SWEEP_SPIN, 0, field, 21);
        if (wobble == 3) {
            for (int i = 1; i < 21; i++) TEST_ASSERT_TRUE(field[i] > field[i - 1]);
        } else {
            for (int i = 0; i < 21; i++) TEST_ASSERT_EQUAL_INT(line[i].az * 256, field[i]);
        }
    }
    // just within the bound, the sums of squares 256 times apart: across the plane (284 times)...
    const int side[4] = { -1, 0, 1, 0 };
    for (int i = 0; i < 21; i++) {
        line[i].x = (uint8_t)(128 + (int)floorf(i * 1.1f + 0.5f));
        line[i].y = (uint8_t)(128 + 6 * side[i % 4]);
    }
    geoFinish(g, line, 21, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 21);
    for (int i = 1; i < 21; i++) TEST_ASSERT_TRUE(field[i] > field[i - 1]);
    // ...and in it (299 times)
    const int wobble[3] = { 1, 1, -2 };
    for (int i = 0; i < 21; i++) {
        line[i].x = (uint8_t)(128 + (int)floorf(i * 1.1f + 0.5f) + 3 * wobble[i % 3]);
        line[i].y = (uint8_t)(128 + 4 * side[i % 4]);
    }
    geoFinish(g, line, 21, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 21);
    for (int i = 1; i < 21; i++) TEST_ASSERT_TRUE(field[i] > field[i - 1]);
    // a line that falls exactly 45 degrees, as close to level as to upright: the palette goes to the right
    for (int i = 0; i < 11; i++) {
        line[i] = { (uint8_t)(78 + i * 10), 128, (uint8_t)(200 - i * 10), 0 };
    }
    geoFinish(g, line, 11, true, false);
    sweepField(g, SWEEP_SPIN, 0, field, 11);
    TEST_ASSERT_EQUAL_INT(0, field[0]);
    TEST_ASSERT_EQUAL_INT(65535, field[10]);

    // a garland that lies in a ring on a table: level, but not flat seen from above; it turns round its axis
    LedPos ring[24];
    for (int i = 0; i < 24; i++) {
        float a = i * 2.0f * 3.14159265f / 24, x = 100.0f * cosf(a), y = 100.0f * sinf(a);
        ring[i] = { (uint8_t)(GEO_AXIS + (int)floorf(x + 0.5f)), (uint8_t)(GEO_AXIS + (int)floorf(y + 0.5f)),
                    (uint8_t)(i % 2), geoAzimuth((int32_t)(x * 100), (int32_t)(y * 100)) };
    }
    geoFinish(g, ring, 24, true, true);
    sweepField(g, SWEEP_SPIN, 0, field, 24);
    for (int i = 0; i < 24; i++) TEST_ASSERT_EQUAL_INT(ring[i].az * 256, field[i]);

    // a tree 40 wide and 255 tall whose depth the map has squashed to 0.3: it turns round its axis
    LedPos tree[121];
    for (int i = 0; i < 120; i++) {
        float h = i / 119.0f, a = h * 8 * 2.0f * 3.14159265f, r = 20.0f * (1.0f - h);
        float x = r * cosf(a), y = 0.3f * r * sinf(a);
        tree[i] = { (uint8_t)(GEO_AXIS + (int)floorf(x + 0.5f)), (uint8_t)(GEO_AXIS + (int)floorf(y + 0.5f)),
                    (uint8_t)floorf(h * 255.0f + 0.5f), geoAzimuth((int32_t)(x * 100), (int32_t)(y * 100)) };
    }
    geoFinish(g, tree, 120, true, true);
    sweepField(g, SWEEP_SPIN, 0, field, 120);
    for (int i = 0; i < 120; i++) TEST_ASSERT_EQUAL_INT(tree[i].az * 256, field[i]);

    // a slim tree with one LED far off it (a reflection the map kept): it still turns round its axis,
    // though the box of its positions is a wall's
    for (int i = 0; i < 120; i++) {
        float h = i / 119.0f, a = h * 8 * 2.0f * 3.14159265f, r = 15.0f * (1.0f - h);
        float x = r * cosf(a), y = r * sinf(a);
        tree[i] = { (uint8_t)(60 + (int)floorf(x + 0.5f)), (uint8_t)(GEO_AXIS + (int)floorf(y + 0.5f)),
                    (uint8_t)floorf(h * 255.0f + 0.5f), geoAzimuth((int32_t)(x * 100), (int32_t)(y * 100)) };
    }
    tree[120] = { 210, 128, 128, 0 };
    geoFinish(g, tree, 121, true, true);
    sweepField(g, SWEEP_SPIN, 0, field, 121);
    for (int i = 0; i < 121; i++) TEST_ASSERT_EQUAL_INT(tree[i].az * 256, field[i]);
}

void test_sweep_palette_moves_towards_the_greater_places() {
    const int field[] = { 1000, 1000 + 4096, -3000, 70000 };
    Color before[4], after[4];
    sweepPalette(field, 4, 500, palStripes, before);
    sweepPalette(field, 4, 500 + 4096, palStripes, after);
    // the colour of a place is that of the palette there, the phase taken off
    TEST_ASSERT_TRUE(sameColor(palStripes.getPalColorCycle16(500), before[0]));
    // what was at a place is 4096 further once the phase has grown by 4096
    TEST_ASSERT_TRUE(sameColor(before[0], after[1]));
    TEST_ASSERT_FALSE(sameColor(before[0], after[0]));
    // a place outside the period wraps into it, a negative one as well
    TEST_ASSERT_TRUE(sameColor(palStripes.getPalColorCycle16((uint16_t)(65536 - 3500)), before[2]));
    TEST_ASSERT_TRUE(sameColor(palStripes.getPalColorCycle16(70000 - 65536 - 500), before[3]));
    // and so does the phase: with a step that divides the period the frames repeat exactly
    uint16_t phase = 500;
    for (int frame = 0; frame < 512; frame++) phase = (uint16_t)(phase - 128);
    sweepPalette(field, 4, phase, palStripes, after);
    TEST_ASSERT_EQUAL_MEMORY(before, after, sizeof(before));
}

void test_sweep_turns_of_the_wire_choose_the_rings() {
    LedPos pos[TREE_LEDS];
    LedGeometry g;
    const float turns[] = { 3, 4, 6, 8, 12, -8 };
    for (float t : turns) {
        makeTree(pos, TREE_LEDS, t);
        geoFinish(g, pos, TREE_LEDS, true, true);
        // the turns are counted whichever way the wire is wound; the top, where the wire is next to the
        // axis, adds some noise
        TEST_ASSERT_INT_WITHIN(96, (int)(fabsf(t) * 256), sweepTurns(g));
        // rings as wide as these are whole on a garland of 7 turns or more, so two of them at a time;
        // with fewer turns the ring is twice as wide, and alone
        TEST_ASSERT_EQUAL_INT(fabsf(t) >= 7 ? 2 : 1, sweepRiseRings(g));
    }
}

void test_sweep_turns_are_the_steps_of_the_azimuth_summed() {
    // steps of an eighth of a turn: 55 of them are not 7 turns, 56 are
    static LedPos pos[60];
    LedGeometry g;
    for (int steps = 55; steps <= 56; steps++) {
        for (int i = 0; i <= steps; i++) pos[i] = { 128, 128, (uint8_t)(i * 4), (uint8_t)(i * 32) };
        geoFinish(g, pos, steps + 1, true, true);
        TEST_ASSERT_EQUAL_INT(steps * 32, sweepTurns(g));
        TEST_ASSERT_EQUAL_INT(steps == 56 ? 2 : 1, sweepRiseRings(g));
    }
}

void test_sweep_rise_field_has_the_rings_over_the_height() {
    LedPos pos[TREE_LEDS];
    makeTree(pos, TREE_LEDS, 8);
    LedGeometry g;
    geoFinish(g, pos, TREE_LEDS, true, true);
    int one[TREE_LEDS], two[TREE_LEDS];
    sweepRiseField(g, 1, one, TREE_LEDS);
    sweepRiseField(g, 2, two, TREE_LEDS);
    TEST_ASSERT_EQUAL_INT(0, one[0]);
    TEST_ASSERT_EQUAL_INT(65535, one[TREE_LEDS - 1]);
    TEST_ASSERT_EQUAL_INT(2 * 65535, two[TREE_LEDS - 1]);
    for (int i = 0; i < TREE_LEDS; i++) TEST_ASSERT_EQUAL_INT(2 * one[i], two[i]);
}

// three colours a ring can have, red, green and blue, and three it cannot
static Color ringColors[] = { 0xFF0000, 0x000000, 0x00FF00, 0x220000, 0x0000FF, 0x3F3F3F };
static Palette palRings = { 6, ringColors };

// which of the three a LED shows: 0 red, 1 green, 2 blue; -1 when it is dark, 99 for anything else
static int ringOf(const Color& c) {
    if (c.r == 0 && c.g == 0 && c.b == 0) return -1;
    if (c.g == 0 && c.b == 0) return 0;
    if (c.r == 0 && c.b == 0) return 1;
    if (c.r == 0 && c.g == 0) return 2;
    return 99;
}

void test_sweep_lit_color_skips_what_would_not_be_seen() {
    TEST_ASSERT_FALSE(sweepIsLit(Color(0x000000)));
    TEST_ASSERT_FALSE(sweepIsLit(Color(63, 63, 63)));
    TEST_ASSERT_TRUE(sweepIsLit(Color(0, 64, 0)));

    TEST_ASSERT_EQUAL_INT(0, ringOf(sweepLitColor(palRings, 0)));
    TEST_ASSERT_EQUAL_INT(1, ringOf(sweepLitColor(palRings, 1)));
    TEST_ASSERT_EQUAL_INT(2, ringOf(sweepLitColor(palRings, 2)));
    TEST_ASSERT_EQUAL_INT(0, ringOf(sweepLitColor(palRings, 3))); // round and round
    TEST_ASSERT_EQUAL_INT(1, ringOf(sweepLitColor(palRings, 301)));
    TEST_ASSERT_TRUE(sameColor(Color(0xFF0000), sweepLitColor(palRings, 0))); // as it is in the palette

    // "fire": the black and the darkest red are no rings
    TEST_ASSERT_TRUE(sameColor(Color(0x880000), sweepLitColor(palFire, 0)));
    TEST_ASSERT_TRUE(sameColor(Color(0xFFCC00), sweepLitColor(palFire, 3)));
    TEST_ASSERT_TRUE(sameColor(Color(0x880000), sweepLitColor(palFire, 4)));

    // a palette without a colour for a ring
    Color darkColors[] = { 0x000000, 0x200020 };
    Palette dark = { 2, darkColors };
    TEST_ASSERT_TRUE(sameColor(Color(), sweepLitColor(dark, 0)));
    TEST_ASSERT_TRUE(sameColor(Color(), sweepLitColor(dark, 7)));
}

void test_sweep_lit_color_never_gives_two_rings_of_one_colour() {
    Color w = 0xE0E0E0, r = 0xF00000, y = 0xFFE700, p = 0xFF00C1;
    // white, red, white: the last white is the first one again
    Color wrw[] = { w, r, w };
    Palette blr = { 3, wrw };
    for (uint32_t n = 0; n < 6; n++) TEST_ASSERT_TRUE(sameColor(n % 2 ? r : w, sweepLitColor(blr, n)));
    // a colour twice in a row, a dark colour between two of one colour
    Color twice[] = { y, p, p, 0x000000, p, w };
    Palette ny = { 6, twice };
    TEST_ASSERT_TRUE(sameColor(y, sweepLitColor(ny, 0)));
    TEST_ASSERT_TRUE(sameColor(p, sweepLitColor(ny, 1)));
    TEST_ASSERT_TRUE(sameColor(w, sweepLitColor(ny, 2)));
    TEST_ASSERT_TRUE(sameColor(y, sweepLitColor(ny, 3)));
    // two colours that differ in blue only are two colours
    Color blues[] = { 0x4000FF, 0x400000 };
    Palette pb = { 2, blues };
    TEST_ASSERT_TRUE(sameColor(Color(0x4000FF), sweepLitColor(pb, 0)));
    TEST_ASSERT_TRUE(sameColor(Color(0x400000), sweepLitColor(pb, 1)));
    // a palette of one colour, however many times, is that colour
    Color one[] = { w, w, w };
    Palette same = { 3, one };
    TEST_ASSERT_TRUE(sameColor(w, sweepLitColor(same, 0)));
    TEST_ASSERT_TRUE(sameColor(w, sweepLitColor(same, 5)));
}

void test_sweep_rise_rings_climb_and_keep_their_colour() {
    // 256 LEDs evenly over the height, three periods of rings: a LED that is lit keeps one colour while a
    // ring passes it, and, with one ring, the brightest LED is higher 8 frames later
    for (int rings = 1; rings <= SWEEP_RISE_MAX_RINGS; rings++) {
        const int n = 256;
        int field[n];
        int last[n];
        for (int i = 0; i < n; i++) {
            field[i] = i * 256 * rings;
            last[i] = -1;
        }
        int peakBefore[8];
        uint16_t phase = 0;
        uint32_t ring = 0;
        for (int frame = 0; frame < 3 * 128; frame++) {
            Color out[n];
            sweepRise(field, n, rings, phase, ring, palRings, out);
            int peak = -1, best = -1;
            for (int i = 0; i < n; i++) {
                int now = ringOf(out[i]);
                TEST_ASSERT_TRUE(now != 99);
                if (now >= 0 && last[i] >= 0) TEST_ASSERT_EQUAL_INT(last[i], now);
                last[i] = now;
                int light = out[i].r + out[i].g + out[i].b;
                if (light > best) {
                    best = light;
                    peak = i;
                }
            }
            if (rings == 1) {
                // away from the top, where the ring leaves, and from the bottom, where the next one enters
                int before = frame >= 8 ? peakBefore[frame % 8] : -1;
                if (before > 20 && before < 230 && peak > 20 && peak < 250) TEST_ASSERT_TRUE(peak > before);
                peakBefore[frame % 8] = peak;
            }
            uint32_t next = (uint32_t)phase + 512u * (uint32_t)rings;
            ring += next >> 16;
            phase = (uint16_t)next;
        }
    }
}

void test_sweep_rise_ring_is_brightest_in_its_middle() {
    // 256 LEDs spread evenly over one period. At the phase 0 a ring is about to enter at the bottom, and the
    // one before it is the upper half of the period: the LEDs 128..256, its middle is the LED 192
    const int n = 256;
    int field[n];
    for (int i = 0; i < n; i++) field[i] = i * 256;
    Color whiteColors[] = { 0xFFFFFF };
    Palette white = { 1, whiteColors };
    Color out[n];
    sweepRise(field, n, 1, 0, 0, white, out);

    int lit = 0;
    for (int i = 0; i < n; i++) {
        TEST_ASSERT_EQUAL_UINT8(out[i].r, out[i].g);
        TEST_ASSERT_EQUAL_UINT8(out[i].r, out[i].b);
        if (out[i].r > 0) lit++;
    }
    for (int i = 0; i <= 128; i++) TEST_ASSERT_EQUAL_UINT8(0, out[i].r); // the dark half, and the edge of the ring
    TEST_ASSERT_TRUE(out[129].r > 0);
    for (int i = 129; i < 192; i++) TEST_ASSERT_TRUE(out[i].r <= out[i + 1].r);
    TEST_ASSERT_EQUAL_UINT8(255, out[192].r); // the colour of the palette as it is
    for (int i = 192; i < n - 1; i++) TEST_ASSERT_TRUE(out[i].r >= out[i + 1].r);
    // a parabola, not a line: half way from the middle to the edge three quarters of the colour are there
    TEST_ASSERT_INT_WITHIN(1, 191, out[160].r);
    TEST_ASSERT_INT_WITHIN(1, 191, out[224].r);
    // half of the garland is lit
    TEST_ASSERT_EQUAL_INT(127, lit);
}

void test_sweep_rise_every_ring_keeps_its_color_all_the_way_up() {
    for (int rings = 1; rings <= SWEEP_RISE_MAX_RINGS; rings++) {
        // the lowest LED of a garland and the highest one
        const int field[] = { 0, 65535 * rings };
        const int step = 512 * rings;
        uint16_t phase = 0;
        uint32_t ring = 0;
        int seen[2][32];
        int count[2] = { 0, 0 };
        int last[2] = { -1, -1 };
        for (int frame = 0; frame < 12 * 128; frame++) {
            Color out[2];
            sweepRise(field, 2, rings, phase, ring, palRings, out);
            for (int k = 0; k < 2; k++) {
                int now = ringOf(out[k]);
                TEST_ASSERT_TRUE(now != 99);
                if (now >= 0) {
                    if (last[k] < 0) {
                        if (count[k] < 32) seen[k][count[k]] = now; // a ring has reached the LED...
                        count[k]++;
                    } else {
                        TEST_ASSERT_EQUAL_INT(last[k], now);        // ...and is of one colour while it passes
                    }
                }
                last[k] = now;
            }
            uint32_t next = (uint32_t)phase + (uint32_t)step;
            ring += next >> 16;
            phase = (uint16_t)next;
        }
        TEST_ASSERT_TRUE(count[0] >= 10 && count[0] <= 32);
        TEST_ASSERT_TRUE(count[1] >= 10 && count[1] <= 32);
        for (int j = 0; j + rings < 10; j++) {
            // the rings come in the order of the palette, what cannot be a ring skipped...
            TEST_ASSERT_EQUAL_INT((seen[0][j] + 1) % 3, seen[0][j + 1]);
            // ...and the ring that has passed the lowest LED reaches the highest one `rings` rings later
            TEST_ASSERT_EQUAL_INT(seen[0][j], seen[1][j + rings]);
        }
    }
}

void test_sweep_rise_draws_with_any_palette() {
    // whatever the number of the ring: a long palette, a short one, one without a colour for a ring
    const int n = 64;
    int field[n];
    for (int i = 0; i < n; i++) field[i] = i * (2 * 65535 / (n - 1));
    Color darkColors[] = { 0x000000, 0x200020 };
    Palette dark = { 2, darkColors };
    Palette* order[] = { &palStripes, &palTwo, &dark, &palRings };
    uint16_t phase = 0;
    uint32_t ring = 0;
    Color out[n];
    for (int frame = 0; frame < 4 * 300; frame++) {
        Palette* p = order[frame / 300];
        sweepRise(field, n, 2, phase, ring, *p, out);
        int lit = 0;
        for (int i = 0; i < n; i++) {
            if (out[i].r != 0 || out[i].g != 0 || out[i].b != 0) lit++;
        }
        if (p == &dark) {
            TEST_ASSERT_EQUAL_INT(0, lit);
        } else {
            TEST_ASSERT_TRUE(lit > n / 3 && lit <= n / 2);
        }
        uint32_t next = (uint32_t)phase + 1024u;
        ring += next >> 16;
        phase = (uint16_t)next;
    }
}

// ---------- fire (fire.h) ----------

static int fireHeightOf(int place) { return place & 0xFF; }
static int fireSideOf(int place) { return place >> 8; }
static int firePlaceOf(int side, int height) { return (side << 8) | height; }

void test_sweep_shape_of_a_garland() {
    LedPos pos[TREE_LEDS];
    LedGeometry g;
    makeTree(pos, TREE_LEDS, 8);
    geoFinish(g, pos, TREE_LEDS, true, true);
    SweepShape s = sweepShape(g, TREE_LEDS);
    TEST_ASSERT_EQUAL_INT(SWEEP_SHAPE_VOLUME, s.kind);
    TEST_ASSERT_INT_WITHIN(6, 116, s.extent); // 120 at the foot, less what a turn climbs

    makeWall(pos, 60);
    geoFinish(g, pos, 80, true, false);
    s = sweepShape(g, 80);
    TEST_ASSERT_EQUAL_INT(SWEEP_SHAPE_WALL, s.kind);
    TEST_ASSERT_INT_WITHIN(1, 200, s.extent); // its width, though it is 100 wide for the front of the map
    TEST_ASSERT_FLOAT_WITHIN(1.0f, s.lo, s.along(pos[0]));
    TEST_ASSERT_FLOAT_WITHIN(1.0f, s.hi, s.along(pos[9]));

    for (int i = 0; i < 10; i++) pos[i] = { (uint8_t)(28 + 20 * i), 128, (uint8_t)(20 * i), 0 };
    geoFinish(g, pos, 10, true, false);
    TEST_ASSERT_EQUAL_INT(SWEEP_SHAPE_LINE, sweepShape(g, 10).kind);

    for (int i = 0; i < 10; i++) pos[i].z = (uint8_t)(i & 3);
    geoFinish(g, pos, 10, true, false);
    TEST_ASSERT_EQUAL_INT(SWEEP_SHAPE_LEVEL, sweepShape(g, 10).kind);

    for (int i = 0; i < 10; i++) pos[i] = { (uint8_t)(127 + i % 3), 128, (uint8_t)(20 * i), 0 };
    geoFinish(g, pos, 10, true, false);
    TEST_ASSERT_EQUAL_INT(SWEEP_SHAPE_UPRIGHT, sweepShape(g, 10).kind);
    TEST_ASSERT_EQUAL_INT(SWEEP_SHAPE_UPRIGHT, sweepShape(g, 0).kind);
}

void test_fire_cells_are_a_quarter_of_the_height_wide() {
    TEST_ASSERT_EQUAL_INT(4, fireCells(100, 100));
    TEST_ASSERT_EQUAL_INT(8, fireCells(500, 255));
    TEST_ASSERT_EQUAL_INT(1, fireCells(5, 255)); // never none
    TEST_ASSERT_EQUAL_INT(FIRE_MAX_CELLS, fireCells(1134, 20));
    TEST_ASSERT_EQUAL_INT(FIRE_MAX_CELLS, fireCells(255, 0)); // no height to divide by
}

void test_fire_places_on_a_tree_go_round_it() {
    LedPos pos[TREE_LEDS];
    makeTree(pos, TREE_LEDS, 8);
    LedGeometry g;
    geoFinish(g, pos, TREE_LEDS, true, true);
    int place[TREE_LEDS];
    const int cells = firePlaces(g, place, TREE_LEDS);
    // spread evenly by the height, the LEDs are 30 off the axis on average: about 280 round, 255 tall
    TEST_ASSERT_EQUAL_INT(4, cells);
    for (int i = 0; i < TREE_LEDS; i++) {
        TEST_ASSERT_EQUAL_INT(g.height(i), fireHeightOf(place[i]));
        TEST_ASSERT_EQUAL_INT(pos[i].az * cells, fireSideOf(place[i]));
    }
}

void test_fire_tongues_are_as_wide_with_a_lead_on_the_floor() {
    // A cone 255 tall and 100 wide at the foot, wound evenly; then its first LEDs trail over the floor to where
    // the garland is more than twice as wide
    LedPos pos[300];
    int place[300];
    LedGeometry g;
    for (int lead = 0; lead <= 10; lead += 5) {
        for (int i = 0; i < 300; i++) {
            const float h = 1 - sqrtf(1 - i / 300.0f), a = h * 15 * 2 * 3.14159265f;
            const float r = i < lead ? 50 + 75 * (1 - (float)i / lead) : 50 * (1 - h);
            const float x = r * cosf(i < lead ? 0 : a), y = r * sinf(i < lead ? 0 : a);
            pos[i] = { (uint8_t)(GEO_AXIS + (int)floorf(x + 0.5f)), (uint8_t)(GEO_AXIS + (int)floorf(y + 0.5f)),
                       (uint8_t)(h * 256), geoAzimuth((int32_t)(x * 100), (int32_t)(y * 100)) };
        }
        geoFinish(g, pos, 300, true, true);
        TEST_ASSERT_EQUAL_INT(5, firePlaces(g, place, 300)); // about 310 round
    }
    // a column of the same width has all its LEDs at its side, and is no wider than it is
    for (int i = 0; i < 300; i++) {
        const float a = i * 0.3f;
        pos[i] = { (uint8_t)(GEO_AXIS + (int)floorf(50 * cosf(a) + 0.5f)), (uint8_t)(GEO_AXIS + (int)floorf(50 * sinf(a) + 0.5f)),
                   (uint8_t)(i * 255 / 299), geoAzimuth((int32_t)(cosf(a) * 1000), (int32_t)(sinf(a) * 1000)) };
    }
    geoFinish(g, pos, 300, true, true);
    TEST_ASSERT_EQUAL_INT(5, firePlaces(g, place, 300));
}

void test_fire_places_on_a_narrow_curtain_go_across_it() {
    // 30 wide and 247 tall, a line for sweepShape(). By the azimuth it would be two halves, each burning as one
    LedPos pos[80];
    for (int i = 0; i < 80; i++) {
        pos[i] = { (uint8_t)(113 + i % 4 * 10), 128, (uint8_t)(i / 4 * 13), (uint8_t)(i % 4 < 2 ? 128 : 0) };
    }
    LedGeometry g;
    geoFinish(g, pos, 80, true, false);
    int place[80];
    TEST_ASSERT_EQUAL_INT(2, firePlaces(g, place, 80));
    for (int i = 0; i < 80; i++) {
        if (i % 4 > 0) TEST_ASSERT_TRUE(fireSideOf(place[i]) > fireSideOf(place[i - 1]) + 64);
        TEST_ASSERT_EQUAL_INT(g.height(i), fireHeightOf(place[i]));
    }
}

void test_fire_places_on_a_wall_go_along_it() {
    // whatever way the wall faces; and its ends are in cells of their own, so that they do not burn alike
    const float yaws[] = { 0, 30, 60, 90, 135 };
    for (float yaw : yaws) {
        LedPos pos[80];
        makeWall(pos, yaw);
        LedGeometry g;
        geoFinish(g, pos, 80, true, false);
        int place[80];
        const int cells = firePlaces(g, place, 80);
        TEST_ASSERT_EQUAL_INT(9, cells); // 200 by 100: 8 steps of a quarter of the height, and both ends
        const bool back = fireSideOf(place[0]) > fireSideOf(place[9]); // the main direction may point either way
        for (int i = 0; i < 80; i++) {
            const int col = back ? 9 - i % 10 : i % 10;
            TEST_ASSERT_INT_WITHIN(16, col * (cells - 1) * 256 / 9, fireSideOf(place[i]));
            TEST_ASSERT_TRUE(fireSideOf(place[i]) >= 0 && fireSideOf(place[i]) < (cells - 1) * 256);
            TEST_ASSERT_EQUAL_INT(g.height(i), fireHeightOf(place[i]));
        }
    }
}

void test_fire_places_on_an_upright_line_are_one_tongue() {
    // the noise of the map next to the axis gives any azimuth
    LedPos pos[52];
    for (int i = 0; i < 52; i++) {
        pos[i] = { (uint8_t)(126 + i * 7 % 5), (uint8_t)(126 + i * 3 % 5), (uint8_t)(i * 5), (uint8_t)(i * 77) };
    }
    LedGeometry g;
    geoFinish(g, pos, 52, true, true);
    int place[52];
    TEST_ASSERT_EQUAL_INT(1, firePlaces(g, place, 52));
    for (int i = 0; i < 52; i++) TEST_ASSERT_EQUAL_INT(g.height(i), place[i]);
}

void test_fire_garland_without_a_height_is_embers() {
    LedPos pos[64];
    LedGeometry g;
    int place[64];
    // a level line; its height, the noise of the map, does not matter
    for (int i = 0; i < 64; i++) pos[i] = { (uint8_t)(1 + i * 4), 128, (uint8_t)(i % 5), 0 };
    geoFinish(g, pos, 64, true, false);
    TEST_ASSERT_EQUAL_INT(FIRE_MAX_CELLS, firePlaces(g, place, 64));
    for (int i = 0; i < 64; i++) TEST_ASSERT_EQUAL_INT(FIRE_EMBERS, fireHeightOf(place[i]));
    TEST_ASSERT_EQUAL_INT(0, fireSideOf(place[0]));
    TEST_ASSERT_EQUAL_INT((FIRE_MAX_CELLS - 1) * 256 - 1, fireSideOf(place[63]));
    // a level ring
    for (int i = 0; i < 64; i++) {
        const float a = i * 2 * 3.14159265f / 64;
        pos[i] = { (uint8_t)(128 + (int)(100 * cosf(a))), (uint8_t)(128 + (int)(100 * sinf(a))), 0, (uint8_t)(i * 4) };
    }
    geoFinish(g, pos, 64, true, true);
    TEST_ASSERT_EQUAL_INT(FIRE_MAX_CELLS, firePlaces(g, place, 64));
    for (int i = 0; i < 64; i++) {
        TEST_ASSERT_EQUAL_INT(FIRE_EMBERS, fireHeightOf(place[i]));
        TEST_ASSERT_EQUAL_INT(i * 4 * FIRE_MAX_CELLS, fireSideOf(place[i]));
    }
    // all the LEDs at one place: nothing to divide by
    for (int i = 0; i < 64; i++) pos[i] = { 128, 128, 0, 0 };
    geoFinish(g, pos, 64, true, true);
    TEST_ASSERT_EQUAL_INT(1, firePlaces(g, place, 64));
    assertAll(FIRE_EMBERS, place, 64);
}

void test_fire_field_is_smooth_between_its_cells() {
    uint8_t cells[FIRE_ROWS][4];
    rngState = 1;
    for (int r = 0; r < FIRE_ROWS; r++) for (int c = 0; c < 4; c++) cells[r][c] = rngb();
    // the cells themselves; rows are taken modulo FIRE_ROWS, also below the first one
    for (int r = -20; r < 20; r++) {
        for (int c = 0; c < 3; c++) {
            TEST_ASSERT_EQUAL_UINT32(cells[r & (FIRE_ROWS - 1)][c], fireField(cells[0], 4, 3, c * 256, (uint16_t)(r * 256)));
        }
    }
    // half way between two of them, on either axis and over the seam: the third cell is next to the first
    // one, the fourth of the row is not used
    TEST_ASSERT_UINT32_WITHIN(1, (cells[0][0] + cells[0][1]) / 2, fireField(cells[0], 4, 3, 128, 0));
    TEST_ASSERT_UINT32_WITHIN(1, (cells[0][2] + cells[0][0]) / 2, fireField(cells[0], 4, 3, 2 * 256 + 128, 0));
    TEST_ASSERT_UINT32_WITHIN(1, (cells[1][1] + cells[2][1]) / 2, fireField(cells[0], 4, 3, 256, 256 + 128));
    TEST_ASSERT_UINT32_WITHIN(1, (cells[7][1] + cells[0][1]) / 2, fireField(cells[0], 4, 3, 256, 7 * 256 + 128));
    // level next to a cell, on either side of it: no crease there
    TEST_ASSERT_TRUE(fireSmooth(8) < 4);
    TEST_ASSERT_TRUE(fireSmooth(247) > 251);
    const uint8_t edge[FIRE_ROWS][2] = { { 0, 255 }, { 255, 0 } };
    TEST_ASSERT_TRUE(fireField(edge[0], 2, 2, 8, 0) < 4);
    TEST_ASSERT_TRUE(fireField(edge[0], 2, 2, 0, 8) < 4);
    // no jumps: a step of 1/256 of a cell changes it by 1.5 / 256 of the difference at most
    for (int row = 0; row < FIRE_ROWS * 256; row += 37) {
        for (int side = 0; side < 3 * 256; side++) {
            const int here = (int)fireField(cells[0], 4, 3, side, (uint16_t)row);
            const int next = (int)fireField(cells[0], 4, 3, (side + 1) % (3 * 256), (uint16_t)row);
            const int above = (int)fireField(cells[0], 4, 3, side, (uint16_t)(row + 1));
            TEST_ASSERT_INT_WITHIN(3, here, next);
            TEST_ASSERT_INT_WITHIN(3, here, above);
        }
    }
}

void test_fire_spots_climb_and_keep_their_heat() {
    // What is at one height is higher later, the same all over the row: nothing changes in the rows that are
    // over the garland. In 48 frames the broad field climbs a half of the height and the fine one three
    // quarters. Long enough for the 16 bits of the rise to wrap, which the broad one does in 8192 frames.
    static Fire fire, before;
    rngState = 2;
    fireLight(fire, 5);
    for (int start = 0; start < 400; start++) {
        before = fire;
        for (int f = 0; f < 48; f++) fireRise(fire);
        for (int side = 0; side < 5 * 256; side += 171) {
            for (int h = 0; h < 128; h += 9) {
                TEST_ASSERT_EQUAL_UINT32(
                    fireField(before.broad[0], FIRE_MAX_CELLS, 5, side, (uint16_t)(before.broadRise - h * FIRE_BROAD_ROWS)),
                    fireField(fire.broad[0], FIRE_MAX_CELLS, 5, side, (uint16_t)(fire.broadRise - (h + 128) * FIRE_BROAD_ROWS)));
            }
            for (int h = 0; h < 64; h += 9) {
                TEST_ASSERT_EQUAL_UINT32(
                    fireField(before.fine[0], FIRE_MAX_FINE, 10, 2 * side, (uint16_t)(before.fineRise - h * FIRE_FINE_ROWS)),
                    fireField(fire.fine[0], FIRE_MAX_FINE, 10, 2 * side, (uint16_t)(fire.fineRise - (h + 192) * FIRE_FINE_ROWS)));
            }
        }
    }
}

void test_fire_heat_is_that_of_the_rows_that_climb() {
    // Every row of cells in turn is brought to every height, which it reaches later the higher that is, and the
    // heat there is made of its cells: of one in the broad field, or of two half and half, and of one of the
    // fine field, whose cells are half as wide
    static Fire fire;
    rngState = 6;
    fireLight(fire, 5);
    for (int row = 0; row < FIRE_ROWS; row++) {
        const uint8_t* broadRow = fire.broad[row];
        const uint8_t* fineRow = fire.fine[(row + 3) & (FIRE_ROWS - 1)];
        for (int h = 0; h < 256; h += 15) {
            fire.broadRise = (uint16_t)(row * 256 + h * FIRE_BROAD_ROWS);
            fire.fineRise = (uint16_t)((row + 3) * 256 + h * FIRE_FINE_ROWS);
            for (int c = 0; c < 10; c++) {
                const int broad = c % 2 == 0 ? broadRow[c / 2] : (broadRow[c / 2] + broadRow[(c / 2 + 1) % 5]) / 2;
                const int sum = (broad * FIRE_BROAD_SHARE + fineRow[c] * (256 - FIRE_BROAD_SHARE)) / 128;
                const int expected = geoClamp8(sum - FIRE_COLD - h * FIRE_COOLING / 256);
                TEST_ASSERT_INT_WITHIN(3, expected, fireHeat(fire, firePlaceOf(c * 128, h)));
            }
        }
    }
}

void test_fire_has_no_seam_round_the_garland() {
    static Fire fire;
    const int cells[] = { 1, 2, 6, 11, FIRE_MAX_CELLS };
    for (int n : cells) {
        rngState = 7;
        fireLight(fire, n);
        for (int f = 0; f < 300; f++) {
            for (int h = 0; h < 256; h += 60) {
                // over the borders of the fine cells, the last one of which is where the garland closes
                for (int side = 127; side < n * 256; side += 128) {
                    TEST_ASSERT_INT_WITHIN(8, fireHeat(fire, firePlaceOf(side, h)),
                                           fireHeat(fire, firePlaceOf((side + 1) % (n * 256), h)));
                }
            }
            fireRise(fire);
        }
    }
}

void test_fire_is_lit_at_once_and_never_repeats() {
    // all the cells are random from the first frame on...
    static Fire fire, other;
    rngState = 8;
    fireLight(fire, FIRE_MAX_CELLS);
    fireLight(other, FIRE_MAX_CELLS);
    int same = 0; // of 384 cells, one or two by chance
    for (int r = 0; r < FIRE_ROWS; r++) {
        for (int c = 0; c < FIRE_MAX_CELLS; c++) same += fire.broad[r][c] == other.broad[r][c];
        for (int c = 0; c < FIRE_MAX_FINE; c++) same += fire.fine[r][c] == other.fine[r][c];
    }
    TEST_ASSERT_TRUE(same < 20);
    // ...and new ones come in all the way round: in 256 frames every row of both fields has been replaced
    other = fire;
    for (int f = 0; f < 256; f++) fireRise(fire);
    same = 0;
    for (int r = 0; r < FIRE_ROWS; r++) {
        for (int c = 0; c < FIRE_MAX_CELLS; c++) same += fire.broad[r][c] == other.broad[r][c];
        for (int c = 0; c < FIRE_MAX_FINE; c++) same += fire.fine[r][c] == other.fine[r][c];
    }
    TEST_ASSERT_TRUE(same < 20);
}

void test_fire_never_jumps() {
    // A row changes only while it is out of sight, so no LED changes in one frame by more than the climb
    // of the two fields makes of it: 1.5 * 255 * (8 / 256 * 170 + 24 / 256 * 86) / 128 = 40, and the roundings
    static Fire fire;
    rngState = 3;
    fireLight(fire, FIRE_MAX_CELLS);
    int places[4 * 9], heat[4 * 9];
    for (int s = 0; s < 4; s++) {
        for (int h = 0; h < 9; h++) places[s * 9 + h] = firePlaceOf(s * 1365, h * 255 / 8);
    }
    for (int i = 0; i < 36; i++) heat[i] = fireHeat(fire, places[i]);
    int most = 0;
    for (int f = 0; f < 9000; f++) {
        fireRise(fire);
        for (int i = 0; i < 36; i++) {
            const int now = fireHeat(fire, places[i]);
            const int step = now > heat[i] ? now - heat[i] : heat[i] - now;
            if (step > most) most = step;
            heat[i] = now;
        }
    }
    TEST_ASSERT_TRUE(most <= 43);
    TEST_ASSERT_TRUE(most >= 20); // and it does flicker
}

void test_fire_dies_out_towards_the_top() {
    static Fire fire;
    rngState = 4;
    fireLight(fire, 8);
    const int LEVELS = 6, FRAMES = 6000;
    long sum[LEVELS] = { 0 }, lit[LEVELS] = { 0 };
    int split = 0; // frames that have both a tongue and a gap half way up
    for (int f = 0; f < FRAMES; f++) {
        for (int l = 0; l < LEVELS; l++) {
            int hot = 0, dark = 0;
            for (int s = 0; s < 8; s++) {
                const int heat = fireHeat(fire, firePlaceOf(s * 256, l * 51));
                sum[l] += heat;
                // from 102 on the colour is dark red at least, below 51 it is next to black
                if (heat >= 102) { lit[l]++; hot++; }
                if (heat < 51) dark++;
            }
            if (l == 3 && hot > 0 && dark > 0) split++;
        }
        fireRise(fire);
    }
    const long all = 8L * FRAMES;
    for (int l = 1; l < LEVELS; l++) {
        TEST_ASSERT_TRUE(sum[l] < sum[l - 1]);
        TEST_ASSERT_TRUE(lit[l] < lit[l - 1]);
    }
    TEST_ASSERT_TRUE(lit[0] > all * 3 / 4);                    // the foot burns nearly everywhere
    TEST_ASSERT_TRUE(sum[LEVELS - 1] < all * 16);              // the top is nearly always dark
    TEST_ASSERT_TRUE(lit[LEVELS - 1] > 0);                     // but a strong tongue does get there
    TEST_ASSERT_TRUE(split > FRAMES * 2 / 3);
}

void test_fire_colors_go_from_the_first_to_the_last() {
    TEST_ASSERT_TRUE(sameColor(fireColors[0], fireColor(palFire, 0)));
    TEST_ASSERT_TRUE(sameColor(fireColors[5], fireColor(palFire, 255)));
    for (int heat = 0; heat < 256; heat++) {
        // the same as the interpolation in floating point
        const Color a = fireColor(palFire, (uint8_t)heat), b = palFire.getPalColor(heat / 255.0f);
        TEST_ASSERT_INT_WITHIN(1, b.r, a.r);
        TEST_ASSERT_INT_WITHIN(1, b.g, a.g);
        TEST_ASSERT_INT_WITHIN(1, b.b, a.b);
        if (heat > 0) { // the hotter, the brighter
            const Color c = fireColor(palFire, (uint8_t)(heat - 1));
            TEST_ASSERT_TRUE(a.r >= c.r && a.g >= c.g);
        }
    }
}

void test_fire_of_any_palette_comes_out_of_the_dark() {
    // these start with a colour, so the first one is reached at FIRE_GLOW and is not there from the start
    Palette* palettes[] = { &pal, &palStripes, &palTwo };
    for (Palette* p : palettes) {
        const Color first = p->colors[0];
        TEST_ASSERT_TRUE(sameColor(Color(), fireColor(*p, 0)));
        TEST_ASSERT_TRUE(sameColor(first, fireColor(*p, FIRE_GLOW)));
        TEST_ASSERT_TRUE(sameColor(p->colors[p->numColors - 1], fireColor(*p, 255)));
        for (int heat = 0; heat < 256; heat++) {
            const Color a = fireColor(*p, (uint8_t)heat);
            const Color b = heat < FIRE_GLOW ? Color().interpolate(first, (float)heat / FIRE_GLOW)
                                             : p->getPalColor((float)(heat - FIRE_GLOW) / (255 - FIRE_GLOW));
            // the step of the palette is rounded down: up to 0.2 % of the way, times the number of the colours
            TEST_ASSERT_INT_WITHIN(8, b.r, a.r);
            TEST_ASSERT_INT_WITHIN(8, b.g, a.g);
            TEST_ASSERT_INT_WITHIN(8, b.b, a.b);
        }
    }
}

void test_fire_draws_every_led_by_its_place() {
    static Fire fire;
    rngState = 5;
    fireLight(fire, 3);
    int place[10];
    for (int i = 0; i < 10; i++) place[i] = firePlaceOf(i * 70, i * 20);
    Color out[11];
    out[10] = Color(1, 2, 3);
    fireDraw(fire, place, 10, palFire, out);
    for (int i = 0; i < 10; i++) TEST_ASSERT_TRUE(sameColor(fireColor(palFire, fireHeat(fire, place[i])), out[i]));
    TEST_ASSERT_TRUE(sameColor(Color(1, 2, 3), out[10]));
}

// ---------- painting ----------

void test_paint_message_sets_the_colors_of_its_leds() {
    Color picture[300];
    picture[5] = Color(1, 2, 3);
    const uint8_t msg[] = { PAINT_MSG_TYPE, 0, 0, 255, 128, 64, 0x2B, 0x01, 7, 8, 9 }; // LEDs 0 and 299
    TEST_ASSERT_TRUE(paintValid(msg, sizeof(msg), 300));
    paintApply(msg, sizeof(msg), picture);
    TEST_ASSERT_EQUAL_UINT8(255, picture[0].r);
    TEST_ASSERT_EQUAL_UINT8(128, picture[0].g);
    TEST_ASSERT_EQUAL_UINT8(64, picture[0].b);
    TEST_ASSERT_EQUAL_UINT8(7, picture[299].r);
    TEST_ASSERT_EQUAL_UINT8(9, picture[299].b);
    TEST_ASSERT_EQUAL_UINT8(2, picture[5].g); // the others stay
    TEST_ASSERT_EQUAL_UINT8(0, picture[298].r);
}

void test_paint_message_of_another_form_is_refused() {
    const uint8_t msg[] = { PAINT_MSG_TYPE, 1, 0, 10, 20, 30, 9, 0, 10, 20, 30 };
    TEST_ASSERT_TRUE(paintValid(msg, sizeof(msg), 10));
    TEST_ASSERT_FALSE(paintValid(msg, sizeof(msg), 9));     // LED 9 is past the end, though LED 1 is not
    TEST_ASSERT_FALSE(paintValid(msg, sizeof(msg), 0));
    TEST_ASSERT_FALSE(paintValid(msg, sizeof(msg) - 1, 10)); // a record cut short
    TEST_ASSERT_FALSE(paintValid(msg, 1, 10));               // no record
    TEST_ASSERT_FALSE(paintValid(msg, 0, 10));
    TEST_ASSERT_FALSE(paintValid(nullptr, 11, 10));          // an empty message of the library has no data
    const uint8_t other[] = { 0x51, 1, 0, 10, 20, 30 };
    TEST_ASSERT_FALSE(paintValid(other, sizeof(other), 10));
    const uint8_t far[] = { PAINT_MSG_TYPE, 0xFF, 0xFF, 10, 20, 30 };
    TEST_ASSERT_FALSE(paintValid(far, sizeof(far), 1024));
}

// ---------- the copy of the settings and the map ----------

// a copy of two files whose bytes are 1, 2, 3...; returns its size
static uint32_t makeBackup(uint8_t* image, uint32_t configSize, uint32_t mapSize) {
    uint32_t size = backupSize(configSize, mapSize);
    memset(image, 0xAA, size); // what malloc() gives is not zeros
    for (uint32_t i = 0; i < configSize + mapSize; i++) image[BACKUP_HEADER_SIZE + i] = (uint8_t)(i + 1);
    backupSeal(image, configSize, mapSize);
    return size;
}

void test_backup_crc_is_that_of_zip() {
    const uint8_t text[] = { '1', '2', '3', '4', '5', '6', '7', '8', '9' };
    TEST_ASSERT_EQUAL_HEX32(0xCBF43926, backupCrc(0, text, sizeof(text)));
    TEST_ASSERT_EQUAL_HEX32(0xCBF43926, backupCrc(backupCrc(0, text, 4), text + 4, 5)); // in pieces
    TEST_ASSERT_EQUAL_HEX32(0, backupCrc(0, text, 0));
}

void test_backup_layout() {
    uint8_t image[64];
    TEST_ASSERT_EQUAL_UINT32(32, makeBackup(image, 7, 3));
    const uint8_t header[] = { 'L', 'B', 'K', 'P', 1, 0, 0, 0, 7, 0, 0, 0, 3, 0, 0, 0 };
    TEST_ASSERT_EQUAL_UINT8_ARRAY(header, image, sizeof(header));
    for (int i = 0; i < 10; i++) TEST_ASSERT_EQUAL_UINT8(i + 1, image[20 + i]);
    TEST_ASSERT_EQUAL_UINT8(0, image[30]); // the padding, so that equal files make equal copies
    TEST_ASSERT_EQUAL_UINT8(0, image[31]);
    TEST_ASSERT_TRUE(backupValid(image, 32));

    // whole words whatever the sizes are
    TEST_ASSERT_EQUAL_UINT32(24, backupSize(1, 0));
    TEST_ASSERT_EQUAL_UINT32(24, backupSize(4, 0));
    TEST_ASSERT_EQUAL_UINT32(28, backupSize(4, 1));
    // a sector of ESP8266 takes the settings and a map of 440 LEDs
    TEST_ASSERT_TRUE(backupSize(500, 16 + 8 * 440) <= 4096);
}

void test_backup_any_broken_byte_is_noticed() {
    uint8_t image[64];
    uint32_t size = makeBackup(image, 13, 24);
    for (uint32_t i = 0; i < size; i++) {
        for (int bit = 0; bit < 8; bit++) {
            image[i] ^= (uint8_t)(1 << bit);
            TEST_ASSERT_FALSE(backupValid(image, size));
            image[i] ^= (uint8_t)(1 << bit);
        }
    }
    TEST_ASSERT_TRUE(backupValid(image, size));
}

void test_backup_cut_short_is_not_taken() {
    uint8_t image[64], cut[64];
    uint32_t size = makeBackup(image, 13, 24);
    // the power went off while the flash, erased to 0xFF, was being written
    for (uint32_t written = 0; written < size; written += 4) {
        memset(cut, 0xFF, sizeof(cut));
        memcpy(cut, image, written);
        uint32_t told = backupHeaderSize(cut, sizeof(cut));
        TEST_ASSERT_TRUE(told == 0 || told == size);
        TEST_ASSERT_FALSE(told != 0 && backupValid(cut, told));
    }
}

void test_backup_header_that_is_none() {
    uint8_t image[64];
    uint32_t size = makeBackup(image, 13, 24);
    TEST_ASSERT_EQUAL_UINT32(size, backupHeaderSize(image, 4096));
    TEST_ASSERT_EQUAL_UINT32(size, backupHeaderSize(image, size));
    TEST_ASSERT_EQUAL_UINT32(0, backupHeaderSize(image, size - 1)); // does not fit
    TEST_ASSERT_FALSE(backupValid(image, size - 4));
    TEST_ASSERT_FALSE(backupValid(image, BACKUP_HEADER_SIZE - 1));

    image[4] = BACKUP_VERSION + 1;
    TEST_ASSERT_EQUAL_UINT32(0, backupHeaderSize(image, 4096));
    image[4] = BACKUP_VERSION;
    backupPut32(image + 8, 0); // no settings
    TEST_ASSERT_EQUAL_UINT32(0, backupHeaderSize(image, 4096));
    // sizes whose sum wraps around to something small
    backupPut32(image + 8, 0xFFFFFFF0u);
    backupPut32(image + 12, 0x20);
    TEST_ASSERT_EQUAL_UINT32(0, backupHeaderSize(image, 4096));

    memset(image, 0xFF, sizeof(image)); // erased flash
    TEST_ASSERT_EQUAL_UINT32(0, backupHeaderSize(image, 4096));
    memset(image, 0, sizeof(image));
    TEST_ASSERT_EQUAL_UINT32(0, backupHeaderSize(image, 4096));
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
    RUN_TEST(test_palette_cycle16_is_the_float_cycle_bit_for_bit);
    RUN_TEST(test_palette_cycle16_wraps_without_a_step);
    RUN_TEST(test_palette_step_stays_within_the_palette);
    RUN_TEST(test_palette_different_color_differs);
    RUN_TEST(test_enabled_count_counts_zero_bits);
    RUN_TEST(test_is_enabled_range);
    RUN_TEST(test_with_enabled_sets_and_clears);
    RUN_TEST(test_pick_skips_disabled_and_current);
    RUN_TEST(test_pick_returns_minus_one_without_candidates);
    RUN_TEST(test_pick_never_returns_start_animation);
    RUN_TEST(test_has_enabled_other_is_whether_pick_finds_one);
    RUN_TEST(test_cycling_mask_skips_what_cannot_play);
    RUN_TEST(test_cycling_mask_leaves_the_stand_in_when_nothing_can_play);
    RUN_TEST(test_parse_time_of_day_valid);
    RUN_TEST(test_parse_time_of_day_invalid);
    RUN_TEST(test_format_time_of_day);
    RUN_TEST(test_schedule_whole_day_is_one_interval);
    RUN_TEST(test_schedule_last_interval_goes_over_midnight);
    RUN_TEST(test_schedule_border_at_midnight);
    RUN_TEST(test_schedule_five_borders_make_five_intervals);
    RUN_TEST(test_schedule_untimed_is_the_longest_interval_that_is_on);
    RUN_TEST(test_schedule_max_brightness);
    RUN_TEST(test_schedule_repair_leaves_a_right_one_alone);
    RUN_TEST(test_schedule_repair_orders_and_drops);
    RUN_TEST(test_schedule_repair_leaves_one_interval_at_least);
    RUN_TEST(test_schedule_repair_leaves_something_to_play);
    RUN_TEST(test_schedule_of_the_night_mode);
    RUN_TEST(test_schedule_of_no_night);
    RUN_TEST(test_schedule_of_a_dark_night_is_off);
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
    RUN_TEST(test_lmap_record_fields);
    RUN_TEST(test_geo_scale_rounds_to_nearest);
    RUN_TEST(test_geo_azimuth_directions);
    RUN_TEST(test_geo_azimuth_diff_takes_the_shorter_arc);
    RUN_TEST(test_geo_band_profile);
    RUN_TEST(test_geo_tall_tree_positions);
    RUN_TEST(test_geo_wide_garland_keeps_one_scale);
    RUN_TEST(test_geo_width_is_taken_from_the_farthest_side);
    RUN_TEST(test_geo_height_scale);
    RUN_TEST(test_geo_flat_garland_has_no_height);
    RUN_TEST(test_geo_extreme_coordinates);
    RUN_TEST(test_geo_leds_without_coordinates_are_placed_between_neighbours);
    RUN_TEST(test_geo_placed_leds_follow_the_line_in_depth_too);
    RUN_TEST(test_geo_cone_is_the_old_height_table);
    RUN_TEST(test_geo_load_tells_why_a_map_is_not_used);
    RUN_TEST(test_geo_load_needs_two_leds_apart);
    RUN_TEST(test_geo_load_reports_a_failed_read);
    RUN_TEST(test_geo_load_is_the_same_through_any_buffer);
    RUN_TEST(test_sweep_rings_field_follows_the_height);
    RUN_TEST(test_sweep_run_goes_by_the_height_only_where_there_is_one);
    RUN_TEST(test_sweep_wire_field_draws_as_the_run_always_did);
    RUN_TEST(test_sweep_wave_field_follows_x);
    RUN_TEST(test_sweep_spin_field_goes_round_without_a_seam);
    RUN_TEST(test_sweep_garland_without_an_extent_changes_as_one);
    RUN_TEST(test_sweep_spin_on_a_wall_turns_in_its_plane);
    RUN_TEST(test_sweep_spin_on_a_line_goes_along_it);
    RUN_TEST(test_sweep_spin_on_a_turned_wall_turns_in_its_plane);
    RUN_TEST(test_sweep_spin_on_a_slanted_or_sagging_line_goes_along_it);
    RUN_TEST(test_sweep_spin_on_a_long_wall_turns_round_its_middle);
    RUN_TEST(test_sweep_extents_at_the_noise_of_the_map);
    RUN_TEST(test_sweep_spread_finds_the_main_direction);
    RUN_TEST(test_sweep_spin_tells_a_leaning_line_from_a_slim_tree);
    RUN_TEST(test_sweep_palette_moves_towards_the_greater_places);
    RUN_TEST(test_sweep_turns_of_the_wire_choose_the_rings);
    RUN_TEST(test_sweep_turns_are_the_steps_of_the_azimuth_summed);
    RUN_TEST(test_sweep_rise_field_has_the_rings_over_the_height);
    RUN_TEST(test_sweep_lit_color_skips_what_would_not_be_seen);
    RUN_TEST(test_sweep_lit_color_never_gives_two_rings_of_one_colour);
    RUN_TEST(test_sweep_rise_rings_climb_and_keep_their_colour);
    RUN_TEST(test_sweep_rise_ring_is_brightest_in_its_middle);
    RUN_TEST(test_sweep_rise_every_ring_keeps_its_color_all_the_way_up);
    RUN_TEST(test_sweep_rise_draws_with_any_palette);
    RUN_TEST(test_sweep_shape_of_a_garland);
    RUN_TEST(test_fire_cells_are_a_quarter_of_the_height_wide);
    RUN_TEST(test_fire_places_on_a_tree_go_round_it);
    RUN_TEST(test_fire_tongues_are_as_wide_with_a_lead_on_the_floor);
    RUN_TEST(test_fire_places_on_a_narrow_curtain_go_across_it);
    RUN_TEST(test_fire_places_on_a_wall_go_along_it);
    RUN_TEST(test_fire_places_on_an_upright_line_are_one_tongue);
    RUN_TEST(test_fire_garland_without_a_height_is_embers);
    RUN_TEST(test_fire_field_is_smooth_between_its_cells);
    RUN_TEST(test_fire_spots_climb_and_keep_their_heat);
    RUN_TEST(test_fire_heat_is_that_of_the_rows_that_climb);
    RUN_TEST(test_fire_has_no_seam_round_the_garland);
    RUN_TEST(test_fire_is_lit_at_once_and_never_repeats);
    RUN_TEST(test_fire_never_jumps);
    RUN_TEST(test_fire_dies_out_towards_the_top);
    RUN_TEST(test_fire_colors_go_from_the_first_to_the_last);
    RUN_TEST(test_fire_of_any_palette_comes_out_of_the_dark);
    RUN_TEST(test_fire_draws_every_led_by_its_place);
    RUN_TEST(test_paint_message_sets_the_colors_of_its_leds);
    RUN_TEST(test_paint_message_of_another_form_is_refused);
    RUN_TEST(test_backup_crc_is_that_of_zip);
    RUN_TEST(test_backup_layout);
    RUN_TEST(test_backup_any_broken_byte_is_noticed);
    RUN_TEST(test_backup_cut_short_is_not_taken);
    RUN_TEST(test_backup_header_that_is_none);
    return UNITY_END();
}
