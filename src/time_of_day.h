#ifndef TIME_OF_DAY_H
#define TIME_OF_DAY_H

// Local time of day as minutes since midnight (0..1439). Header-only and Arduino-free so it can be unit tested on the host.

#define MINUTES_PER_DAY (24 * 60)

// Parses "H:MM", "HH:MM" or "HH:MM:SS" (seconds are ignored, as some browsers send them from <input type="time">).
// Returns minutes since midnight, or -1 when the text is not a valid time.
inline int parseTimeOfDay(const char* s) {
    if (s == nullptr) return -1;
    int parts[3] = {0, 0, 0};
    int count = 0;
    int digits = 0;
    for (;; s++) {
        char c = *s;
        if (c >= '0' && c <= '9') {
            if (++digits > 2) return -1;
            parts[count] = parts[count] * 10 + (c - '0');
        } else if (c == ':' || c == '\0') {
            if (digits == 0) return -1;
            count++;
            if (c == '\0') break;
            if (count == 3) return -1;
            digits = 0;
        } else {
            return -1;
        }
    }
    if (count < 2) return -1;
    if (parts[0] > 23 || parts[1] > 59 || parts[2] > 59) return -1;
    return parts[0] * 60 + parts[1];
}

// Writes "HH:MM" into buf (at least 6 bytes). Values outside the day are wrapped into it.
inline void formatTimeOfDay(int minutes, char* buf) {
    minutes %= MINUTES_PER_DAY;
    if (minutes < 0) minutes += MINUTES_PER_DAY;
    int h = minutes / 60, m = minutes % 60;
    buf[0] = (char)('0' + h / 10);
    buf[1] = (char)('0' + h % 10);
    buf[2] = ':';
    buf[3] = (char)('0' + m / 10);
    buf[4] = (char)('0' + m % 10);
    buf[5] = '\0';
}

// True when `minute` falls into the daily window [from, to). The window may cross midnight (from > to);
// an empty window (from == to) never matches.
inline bool isInDailyWindow(int minute, int from, int to) {
    if (from == to) return false;
    return (from < to) ? (minute >= from && minute < to) : (minute >= from || minute < to);
}

#endif
