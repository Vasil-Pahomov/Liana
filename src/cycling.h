#ifndef CYCLING_H
#define CYCLING_H

#include <stdint.h>
#include "enable_mask.h"

// Random choice for automatic cycling. Header-only and Arduino-free so it can be unit tested on the host.

// returns a value in [from, to)
typedef int (*RandomFn)(int from, int to);

// Picks a random index in [from, to) that is enabled in the mask and differs from `exclude`
// (pass -1 to exclude nothing). Every candidate is equally likely. Returns -1 when there is no candidate.
inline int pickRandomEnabled(uint16_t disabledMask, int count, int from, int to, int exclude, RandomFn rnd) {
    int candidates = 0;
    for (int i = from; i < to; i++) {
        if (i != exclude && isEnabled(disabledMask, i, count)) candidates++;
    }
    if (candidates == 0) return -1;

    int n = rnd(0, candidates);
    for (int i = from; i < to; i++) {
        if (i != exclude && isEnabled(disabledMask, i, count)) {
            if (n == 0) return i;
            n--;
        }
    }
    return -1;
}

// Whether an index in [from, to) other than `exclude` (-1: none) is enabled in the mask, that is whether
// pickRandomEnabled() with the same arguments finds a candidate.
inline bool hasEnabledOther(uint16_t disabledMask, int count, int from, int to, int exclude) {
    for (int i = from; i < to; i++) {
        if (i != exclude && isEnabled(disabledMask, i, count)) return true;
    }
    return false;
}

// The mask random cycling goes by: what the user has excluded and what cannot play now (`unavailableMask`).
// When that leaves nothing in [from, to), `standIn` alone takes part, whatever the masks say of it: an item
// the caller knows can always play. What the user has excluded never comes back by itself.
inline uint16_t cyclingMask(uint16_t disabledMask, uint16_t unavailableMask, int count, int from, int to, int standIn) {
    uint16_t mask = (uint16_t)(disabledMask | unavailableMask);
    if (hasEnabledOther(mask, count, from, to, -1)) return mask;
    return withEnabled(0xFFFF, standIn, count, true);
}

#endif
