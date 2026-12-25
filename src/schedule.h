#ifndef SCHEDULE_H
#define SCHEDULE_H

#include <stdint.h>
#include "enable_mask.h"
#include "time_of_day.h"

// The daily schedule. Header-only and Arduino-free so it can be unit tested on the host.
//
// The day is a circle cut by borders into intervals: an interval lasts from its `start` to the start of the next
// one, the last of the day goes over midnight to the first. So there are as many intervals as borders, 2 to
// SCHEDULE_MAX. One border would cut nothing off: without borders there is one interval, the whole day.

#define SCHEDULE_MAX 5

struct ScheduleInterval {
    int16_t start;          // minutes since midnight, 0..1439; means nothing when there is one interval
    bool on;                // whether the garland is on
    uint8_t brightness;     // 1..255
    // bit masks of the effects/palettes left out of random cycling (enable_mask.h); kept while `on` is false:
    // they count when the garland is switched on by hand. A mask of the effects is 31 bits, what a number of
    // the config file and of the API holds as an int; the bits of the effects there are not yet are as
    // scheduleSeal() has them.
    uint32_t disabledAnims;
    uint16_t disabledPals;
};

struct Schedule {
    uint8_t count;                      // intervals, 1..SCHEDULE_MAX
    ScheduleInterval at[SCHEDULE_MAX];  // ordered by `start`, no two alike
};

// the interval of a minute of the day
inline int scheduleAt(const Schedule& s, int minute) {
    if (s.count <= 1) return 0;
    int found = s.count - 1; // before the first border the last interval of the day before goes on
    for (int i = 0; i < s.count && s.at[i].start <= minute; i++) found = i;
    return found;
}

// the minute interval i ends at: the start of the next one
inline int scheduleEnd(const Schedule& s, int i) {
    return s.at[(i + 1) % s.count].start;
}

// minutes interval i lasts
inline int scheduleLength(const Schedule& s, int i) {
    if (s.count <= 1) return MINUTES_PER_DAY;
    return (scheduleEnd(s, i) - s.at[i].start + MINUTES_PER_DAY) % MINUTES_PER_DAY;
}

// The interval to go by while the time is not known (no internet since the start): the longest of those with
// the garland on; the longest of all when it is off all day.
inline int scheduleUntimed(const Schedule& s) {
    int best = 0;
    for (int i = 1; i < s.count; i++) {
        if (s.at[i].on != s.at[best].on ? s.at[i].on : scheduleLength(s, i) > scheduleLength(s, best)) best = i;
    }
    return best;
}

// the highest brightness of the intervals with the garland on; of all intervals when it is off all day
inline int scheduleMaxBrightness(const Schedule& s) {
    int on = 0, any = 0;
    for (int i = 0; i < s.count; i++) {
        if (s.at[i].brightness > any) any = s.at[i].brightness;
        if (s.at[i].on && s.at[i].brightness > on) on = s.at[i].brightness;
    }
    return on > 0 ? on : any;
}

#define SCHEDULE_ANIMS_ALL 0x7FFFFFFFu // every bit a mask of the effects has

// The bits of the mask of an interval that are for the effects a later firmware brings, `count` and above. An
// interval that plays one effect alone of 1..count-1, a night with a quiet one, has them set: it goes on playing
// that one alone. Any other interval has them clear: a new effect joins the ones it plays.
inline uint32_t scheduleSeal(uint32_t disabledAnims, int count) {
    const uint32_t known = count >= 31 ? SCHEDULE_ANIMS_ALL : ((uint32_t)1 << count) - 1;
    int played = 0;
    for (int i = 1; i < count && i < 31; i++) played += ((disabledAnims >> i) & 1) == 0;
    return played == 1 ? ((disabledAnims | ~known) & SCHEDULE_ANIMS_ALL) : (disabledAnims & known);
}

// Puts right what cannot be: orders the intervals, drops those with a wrong start or the start of another one,
// and lets everything play where the masks leave nothing. A set bit of `anims`/`pals` is an effect/palette there
// is, of the effects 0..animCount-1; the bits of the effects above them are made what scheduleSeal() says.
// Returns whether everything was right already.
inline bool scheduleRepair(Schedule& s, uint32_t anims, uint16_t pals, int animCount) {
    bool right = s.count >= 1 && s.count <= SCHEDULE_MAX;
    int given = s.count <= SCHEDULE_MAX ? s.count : SCHEDULE_MAX;
    ScheduleInterval whole = { 0, true, 100, 0, 0 };
    if (given > 0) whole = s.at[0];
    s.count = 0;
    for (int i = 0; i < given; i++) {
        ScheduleInterval row = s.at[i];
        if (row.start < 0 || row.start >= MINUTES_PER_DAY) { right = false; continue; }
        int to = 0;
        while (to < s.count && s.at[to].start < row.start) to++;
        if (to < s.count && s.at[to].start == row.start) { right = false; continue; }
        if (to < s.count) right = false;
        for (int k = s.count; k > to; k--) s.at[k] = s.at[k - 1];
        s.at[to] = row;
        s.count++;
    }
    if (s.count == 0) { s.count = 1; s.at[0] = whole; }
    if (s.count == 1) s.at[0].start = 0;
    for (int i = 0; i < s.count; i++) {
        ScheduleInterval& row = s.at[i];
        if (row.brightness < 1) { row.brightness = 1; right = false; }
        if ((anims & ~row.disabledAnims) == 0) { row.disabledAnims = 0; right = false; }
        row.disabledAnims = scheduleSeal(row.disabledAnims, animCount);
        if ((pals & ~row.disabledPals) == 0) { row.disabledPals = 0; right = false; }
    }
    return right;
}

// A day with a night of one effect: `day` all the time but from nightStart till nightEnd, when nightAnim plays with
// nightBrightness. It is the default schedule, and what the night mode of the firmware before the schedule turns
// into. An empty night (start and end alike) is none. Brightness 0..255: with 0 the garland was dark, now it is off.
inline Schedule scheduleOfNight(ScheduleInterval day, int dayBrightness, bool night, int nightStart, int nightEnd,
                                int nightAnim, int nightBrightness) {
    day.start = 0;
    day.on = dayBrightness > 0;
    day.brightness = (uint8_t)(dayBrightness > 0 ? dayBrightness : 100);
    Schedule s = {};
    s.count = 1;
    s.at[0] = day;
    if (!night || nightStart == nightEnd) return s;

    ScheduleInterval dark = day;
    dark.on = nightBrightness > 0;
    if (nightBrightness > 0) dark.brightness = (uint8_t)nightBrightness;
    dark.disabledAnims = SCHEDULE_ANIMS_ALL & ~((uint32_t)1 << nightAnim); // nor any effect a later firmware brings
    dark.start = (int16_t)nightStart;
    day.start = (int16_t)nightEnd;
    s.count = 2;
    s.at[0] = nightEnd < nightStart ? day : dark;
    s.at[1] = nightEnd < nightStart ? dark : day;
    return s;
}

#endif
