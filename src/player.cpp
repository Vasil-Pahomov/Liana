#include "player.h"
#include <ezTime.h>
#include "anim.h"
#include "settings.h"
#include "effects.h"
#include "palette.h"
#include "cycling.h"
#include "timeutil.h"
#include "time_of_day.h"
#include "ledmap.h"

Player player;

extern Timezone tz;

// period of the night mode check
static const unsigned long NIGHT_CHECK_MS = 1000;

static int arduinoRandom(int from, int to) {
    return (int)random(from, to);
}

void Player::begin()
{
    animInd = ANIMATION_START_INDEX;
    paletteInd = 0;
    while (!settings.isPalEnabled(paletteInd) && paletteInd < PALETTE_COUNT - 1) {
        paletteInd++;
    }
    dayBrightness = settings.brightness;
    setOutputBrightness(dayBrightness);
    deadline = millis() + START_ANIMATION_MS;
    geoVersion = ledmapVersion(); // anim.begin() has read the map
    apply();
}

bool Player::available(int animId) const
{
    const EffectInfo* info = findEffect(animId);
    return info != nullptr && (!info->needsMap || anim.mapped());
}

// ---- What the player picks by itself: random cycling, the night effect, what replaces an effect that cannot
// play. Any regular effect may need the LED map (EffectInfo::needsMap) or be left out of the build
// (SUPPORT_MAP_EFFECTS), so none of them is taken unchecked. NIGHT_ANIMATION_INDEX is the one that can always
// play: it stands in when nothing else is left. ----

// settings.disabledAnims and the masks of cycling.h hold 16 effects
static_assert(ANIM_COUNT <= 16, "the masks of the effects are 16 bits wide");

uint16_t Player::unavailableMask() const
{
    uint16_t mask = 0;
    for (int id = 1; id < ANIM_COUNT; id++) {
        if (!available(id)) mask |= (uint16_t)(1u << id);
    }
    return mask;
}

uint16_t Player::cycleMask() const
{
    return cyclingMask(settings.disabledAnims, unavailableMask(), ANIM_COUNT, 1, ANIM_COUNT, NIGHT_ANIMATION_INDEX);
}

int Player::pickAnim(int exclude) const
{
    return pickRandomEnabled(cycleMask(), ANIM_COUNT, 1, ANIM_COUNT, exclude, arduinoRandom);
}

int Player::nightAnim() const
{
    return available(settings.nightAnim) ? settings.nightAnim : NIGHT_ANIMATION_INDEX;
}

int Player::fallbackAnim() const
{
    if (nightActive) return nightAnim();
    int next = pickAnim(-1);
    return next >= 0 ? next : ANIMATION_START_INDEX;
}

void Player::syncGeometry()
{
    unsigned version = ledmapVersion();
    if (version == geoVersion) return;
    geoVersion = version;
    int nightWas = nightAnim(); // by the positions the engine has had until now
    anim.reloadGeometry();

    if (mapping()) {
        // The stub of the mode needs no map, and selecting it anew would turn the strip dark in the middle of
        // a pattern. Only what the mode returns to is kept true: the night effect, if that was playing before
        // the mode, is the one the night has on the new positions. Anything else is looked at by mapEnd().
        if (mapPrevNight && mapPrevAnim == nightWas) mapPrevAnim = nightAnim();
    } else {
        // The positions have changed under the running effects. An effect that draws by them has to start
        // over on the new map, or cannot go on without one. The night effect follows the map as well: one
        // that needs it plays as soon as it can, and until then NIGHT_ANIMATION_INDEX stands in for it.
        const EffectInfo* info = findEffect(animInd);
        bool byMap = info != nullptr && info->needsMap;
        int next = animInd;
        if (nightActive && animInd == nightWas) next = nightAnim();
        else if (byMap && !anim.mapped()) next = fallbackAnim();
        if (next != animInd) {
            animInd = next;
            deadline = millis() + settings.cycleMs();
            anim.select(animInd, paletteInd);
        } else if (byMap) {
            anim.select(animInd, paletteInd);
        }
        // no crossfade: what is replaced was set up on the old positions and would fade out on the new ones
        if (byMap) anim.cutTransition();
    }
    notify();
}

void Player::setOutputBrightness(int brightness)
{
    outBrightness = brightness;
    anim.setBrightness(brightness);
}

void Player::apply()
{
    anim.select(animInd, paletteInd);
    notify();
}

void Player::notify()
{
    solidDirty = false; // the state that is reported includes the solid color input
    if (changeHandler) changeHandler();
}

PlayerState Player::state() const
{
    PlayerState s;
    s.anim = animInd;
    s.palette = paletteInd;
    s.on = isOn();
    s.disabledAnims = settings.disabledAnims;
    s.disabledPals = settings.disabledPals;
    s.brightness = outBrightness;
    s.nightActive = nightActive;
    s.ledsOk = anim.ready();
    s.solid = anim.solidParams();
    s.mapping = mapping();
    s.mapUsable = anim.mapped();
    return s;
}

const SolidParams& Player::solid() const
{
    return anim.solidParams();
}

void Player::setSolid(const SolidParams& p)
{
    const SolidParams& old = anim.solidParams();
    // the color wheel of the web page repeats itself while the finger rests on it
    if (p.color.r == old.color.r && p.color.g == old.color.g && p.color.b == old.color.b
        && p.flicker == old.flicker && p.sparks == old.sparks) return;
    anim.setSolidParams(p);
    // reported by tick() once the changes have stopped coming, see SOLID_NOTIFY_MS
    solidDirty = true;
    solidChangedMs = millis();
}

bool Player::isOn() const
{
    return animInd != ANIMATION_OFF_INDEX;
}

bool Player::select(int animId, int palInd)
{
    if (findEffect(animId) == nullptr) return false;
    if (palInd < 0 || palInd >= PALETTE_COUNT) return false;
    // the mapping mode is entered by mapBegin() only, which remembers what to return to
    if (animId == ANIMATION_MAP_INDEX) return false;
    // A map stored a moment ago counts already: the app may select the map test right after the upload.
    // An effect that cannot play changes nothing, the mapping mode included.
    syncGeometry();
    if (!available(animId)) {
        Serial.printf(PSTR("Effect %d needs the LED map\n"), animId);
        return false;
    }
    // Web page, MQTT, button and OTA need no code of their own to end the mapping mode: they all come here
    // and the map effect is replaced like any other. Set before apply() notifies, the handler reads it.
    if (mapping()) lastMapEnd = "player";
    start(animId, palInd);
    return true;
}

void Player::start(int animId, int palInd)
{
    animInd = animId;
    paletteInd = palInd;
    //startup animation has a fixed, shorter duration
    deadline = millis() + ((animInd == ANIMATION_START_INDEX) ? START_ANIMATION_MS : settings.cycleMs());
    apply();
}

void Player::setPalette(int palInd)
{
    if (palInd < 0 || palInd >= PALETTE_COUNT) return;
    paletteInd = palInd;
    if (mapping()) {
        // the palette means nothing to the mapping mode, and selecting its effect anew would turn the strip
        // dark in the middle of a pattern; the effect that follows the mode gets the palette
        notify();
        return;
    }
    // as a selection of the current effect with the new palette: the start animation keeps its own duration
    start(animInd, paletteInd);
}

const char* Player::mapBegin()
{
    // an armed OTA shows its progress effect until the update arrives, so "current" covers "awaited" as well
    if (animInd == ANIMATION_OTA_INDEX) return "ota";
    if (!anim.ready()) return "nostrip";
    if (settings.brightness <= 0) return "dark";

    mapTouch();
    if (!mapping()) {
        mapPrevAnim = animInd;
        mapPrevNight = nightActive;
        animInd = ANIMATION_MAP_INDEX;
        apply();
    }
    return nullptr;
}

void Player::mapTouch()
{
    mapDeadline = millis() + MAP_TIMEOUT_MS;
}

int Player::mapMaxLevel() const
{
    return settings.brightness;
}

void Player::mapEnd(const char* reason)
{
    if (!mapping()) return;

    // What was playing returns, unless the night has begun or ended meanwhile: setNight() changes only the
    // flag and the brightness during the mode, and the remembered effect would undo the switch of the effect.
    // A night that has begun brings the night effect; one that has ended takes the night effect away, as
    // setNight() does. The strip that was off stays off either way.
    // The map is usually stored during the mode and may have been removed in it: what can play is found out
    // before the effect is chosen (and mapPrevAnim follows the night effect, see syncGeometry()).
    syncGeometry();
    int next = mapPrevAnim;
    if (next != ANIMATION_OFF_INDEX && nightActive != mapPrevNight) {
        if (nightActive) {
            next = nightAnim();
        } else if (next == nightAnim()) {
            int other = pickAnim(next);
            if (other >= 0) next = other;
        }
    }
    // what was playing before the mode may have needed a map that is not there any more
    if (!available(next)) next = fallbackAnim();

    lastMapEnd = reason; // before start() notifies, the handler reads it
    Serial.printf(PSTR("Mapping ended: %s\n"), reason);
    // the strip that was off returns to off; the palette is the current one: it may have been changed meanwhile
    start(next, paletteInd);
}

void Player::turnOn()
{
    select(ANIMATION_START_INDEX, paletteInd);
}

void Player::turnOff()
{
    select(ANIMATION_OFF_INDEX, paletteInd);
}

void Player::holdFor(unsigned long ms)
{
    deadline = millis() + ms;
}

void Player::setBrightness(int brightness)
{
    if (brightness < 0) brightness = 0;
    if (brightness > 255) brightness = 255;
    if (!nightActive) dayBrightness = brightness;
    setOutputBrightness(brightness);
    notify();
}

Player::ApplyResult Player::applySettings(const Settings& before)
{
    ApplyResult result = APPLIED;

    // The mapping mode does not survive a save of the strip settings: the number of LEDs and the brightness
    // (the highest level) it told its owner at the start may be different now. Ended first, so that what was
    // playing before it is what starts on the new strip, and the engine is never reallocated in the mode.
    // It ends by the night effect it ran with: the night logic of mapEnd() compares what was playing with that
    // one, and a new night effect of this form would make it miss a night effect that was playing, or put
    // up a stand-in by the old positions. The new night effect replaces the old one below, as it does
    // outside the mode; a night that has begun in the mode so starts the old night effect for a moment, as
    // a night that has lasted through the mode always did. The change handler runs inside the swap, with
    // the old value in the setting: nothing it calls reads the setting (the state has no night effect).
    int nightNew = settings.nightAnim;
    settings.nightAnim = before.nightAnim;
    mapEnd("settings");
    settings.nightAnim = nightNew;

    // The night effect as it was: of the old settings, by what could play until now. Taken before the strip
    // is reallocated below, which may bring the stored LED map into use or out of it.
    int nightWas = available(before.nightAnim) ? before.nightAnim : NIGHT_ANIMATION_INDEX;

    // new buffers and a new strip driver, the current effect starts over on them;
    // an engine that failed to start is retried with whatever the form sent
    bool stripChanged = settings.leds != before.leds || settings.neofeature != before.neofeature;
    if (stripChanged || !anim.ready()) {
        bool wasReady = anim.ready();
        if (anim.reconfigure(settings.leds, settings.neofeature)) {
            // the new buffers have read the stored map anew; it does not fit a strip of another length
            geoVersion = ledmapVersion();
            if (!available(animInd)) {
                animInd = fallbackAnim();
                deadline = millis() + settings.cycleMs();
            }
            anim.select(animInd, paletteInd);
        } else {
            // a restart gives a fresh, unfragmented heap, which may fit what this one does not;
            // the same strip that has already failed at start would fail again
            result = (wasReady || stripChanged) ? NEEDS_RESTART : NO_MEMORY;
        }
    }

    // the form shows the configured brightness, so saving it applies it, replacing one set by MQTT;
    // set before the night check below, so that a night ending here returns to the new value
    dayBrightness = settings.brightness;

    // a new night window takes effect now rather than at the next tick(), so that a night effect changed
    // in the same form is switched once; a night that starts here selects the new night effect itself
    bool wasNight = nightActive;
    int animBefore = animInd;
    bool windowChanged = settings.nightEnabled != before.nightEnabled
        || settings.nightStart != before.nightStart || settings.nightEnd != before.nightEnd;
    if (windowChanged) {
        lastNightCheckMs = millis();
        nightModeUpdate();
    }

    bool timed = animInd != ANIMATION_START_INDEX && animInd != ANIMATION_OFF_INDEX && animInd != ANIMATION_OTA_INDEX;
    // skipped when setNight() above has already changed the effect, so that it changes once
    if (wasNight && animBefore == nightWas && animInd == animBefore && nightAnim() != nightWas) {
        // the previous night effect is playing: the new one replaces it while the night goes on, a random
        // effect if the night has just ended (setNight(false) only leaves the current night effect).
        // An effect chosen by hand at night is left alone, pickNext() returns to the night effect after it.
        // "New" is by what plays: the setting itself, or a strip of another length that has brought the
        // stored LED map into use or out of it for a night effect that needs the map.
        int next = nightActive ? nightAnim() : pickAnim(animInd);
        if (next >= 0 && next != animInd) {
            animInd = next;
            deadline = millis() + settings.cycleMs();
            anim.select(animInd, paletteInd);
        }
    } else if (settings.cycleSeconds != before.cycleSeconds && timed) {
        // the new interval counts from now, otherwise a shorter one would wait for the rest of the old one
        deadline = millis() + settings.cycleMs();
    }

    setOutputBrightness(nightActive ? settings.nightBrightness : dayBrightness);
    notify();
    return result;
}

void Player::setAnimEnabled(int id, bool enabled)
{
    if (id < 0 || id >= ANIM_COUNT) return;
    // nothing to change, nothing to write to the flash
    if (isEnabled(settings.disabledAnims, id, ANIM_COUNT) == enabled) return;
    if (!enabled) {
        // Refused when cycling would be left without an effect that is enabled and can play now. The start
        // animation is not cycled and does not count, nor does an effect that waits for the LED map.
        uint16_t after = withEnabled(settings.disabledAnims, id, ANIM_COUNT, false);
        if (!hasEnabledOther((uint16_t)(after | unavailableMask()), ANIM_COUNT, 1, ANIM_COUNT, -1)) return;
    }
    settings.setAnimEnabled(id, enabled);
    settings.save();
    notify();
}

void Player::setPalEnabled(int index, bool enabled)
{
    if (index < 0 || index >= PALETTE_COUNT) return;
    if (!enabled && settings.enabledPalsCount() <= 1) return;
    settings.setPalEnabled(index, enabled);
    settings.save();
    notify();
}

// switches night mode on/off according to the current local time
void Player::nightModeUpdate()
{
    if (!settings.nightEnabled) {
        setNight(false); // night mode was switched off in the settings while the night was on
        return;
    }
    // timeNeedsSync is a clock that keeps running past a failed NTP refresh (no internet for over an hour):
    // accurate enough for the night window, which would otherwise freeze in its current state
    if (timeStatus() == timeNotSet) return;
    setNight(isInDailyWindow(tz.hour() * 60 + tz.minute(), settings.nightStart, settings.nightEnd));
}

void Player::setNight(bool night)
{
    if (night == nightActive) return;
    nightActive = night;
    if (night) {
        setOutputBrightness(settings.nightBrightness);
        Serial.println(F("Night mode on"));
    } else {
        setOutputBrightness(dayBrightness);
        Serial.println(F("Night mode off"));
    }

    // the effect follows the night right away rather than at a later random change, which may be up to
    // CYCLE_SECONDS_MAX away; the start animation is left to finish and pickNext() takes over after it,
    // an interactive effect (magic, solid color, painting) chosen by hand is left alone: tick() takes it off
    // when its deadline comes, which its open page keeps postponing
    if (animInd > ANIMATION_START_INDEX && animInd < ANIM_COUNT) {
        int next = -1;
        if (night) {
            next = nightAnim();
        } else if (animInd == nightAnim()) {
            next = pickAnim(animInd);
        }
        if (next >= 0 && next != animInd) {
            animInd = next;
            deadline = millis() + settings.cycleMs();
            apply(); // notifies
            return;
        }
    }
    notify();
}

void Player::tick()
{
    // one report for a whole gesture over the color wheel, see setSolid()
    if (solidDirty && millis() - solidChangedMs >= SOLID_NOTIFY_MS) {
        notify();
    }

    // The LED map has been stored or removed over HTTP since the engine read it; also in the mapping mode
    // and while the strip is off, so that the state the clients see is true. Before everything below that
    // picks an effect: what can play is known by then.
    syncGeometry();

    // checked every second rather than at each change, so that the night starts and ends on time
    // whatever the cycling interval is. Also while the strip is off or being updated: setNight() then
    // changes only the flag and the brightness, which keeps a brightness set by MQTT meanwhile on the
    // right side of the day/night split
    if (millis() - lastNightCheckMs >= NIGHT_CHECK_MS) {
        lastNightCheckMs = millis();
        nightModeUpdate();
    }

    // The mapping mode ends by its watchdog only, never by cycling. Checked before everything below that
    // returns early or picks an effect: the strip that was off before the mode must return to off.
    if (mapping()) {
        if (timeReached(mapDeadline)) mapEnd("timeout");
        return;
    }

    // the strip that is off or being updated never changes by itself
    if (animInd == ANIMATION_OFF_INDEX || animInd == ANIMATION_OTA_INDEX) return;

    // Nor does the painted picture, whether its page is open or not: it stays until something else is selected.
    // Only the night takes it off, as it does any effect chosen by hand: at once when no page holds it.
    if (animInd == ANIMATION_PAINT_INDEX && !nightActive) {
        // kept in the recent past: a deadline weeks old would look like one in the future (timeReached())
        if (timeReached(deadline)) deadline = millis();
        return;
    }

    if (!timeReached(deadline)) return;
    deadline = millis() + settings.cycleMs();
    pickNext();
}

// Either the effect or the palette changes, never both at once. Disabled items are skipped, and so are the
// effects that cannot play (see cycleMask()); the start animation (0) never comes up by itself, and
// NIGHT_ANIMATION_INDEX comes up although it is excluded only when nothing else can play.
// At night the night effect stays and only the palette changes.
void Player::pickNext()
{
    // whenever cycling has another effect to offer: the start animation and an effect that cycling would not
    // pick (one excluded from cycling and chosen by hand, the stand-in once the effects it stood in for can
    // play again) give way even to a single one
    bool changeAnim = hasEnabledOther(cycleMask(), ANIM_COUNT, 1, ANIM_COUNT, animInd);
    bool changePal = (animInd != ANIMATION_START_INDEX)
        && (!settings.isPalEnabled(paletteInd) || settings.enabledPalsCount() > 1);

    if (nightActive) {
        // back to the night effect after the start animation or an effect chosen by hand
        changeAnim = (animInd != nightAnim());
        if (changeAnim) changePal = false;
    } else if (animInd >= ANIM_COUNT) {
        // an interactive effect (magic, solid color) is here only while its web page keeps postponing this
        // change; the page is gone, so the effect always gives way to a regular one. A palette change
        // would mean nothing to it and would keep it for one more interval.
        changeAnim = true;
        changePal = false;
    } else if (changeAnim && changePal) {
        if ((cycleMask() >> animInd) & 1) {
            // an effect that cycling would not pick never stays by the coin: it would keep it one more interval
            changePal = false;
        } else if (rngb() & 0x01) {
            changeAnim = false;
        } else {
            changePal = false;
        }
    }

    if (changeAnim) {
        int next = nightActive ? nightAnim() : pickAnim(animInd);
        if (next >= 0) {
            Serial.print(F("anim->"));
            animInd = next;
            if (animInd == ANIMATION_START_INDEX) {
                deadline = millis() + START_ANIMATION_MS;
            }
            apply();
        }
    }
    if (changePal) {
        int next = pickRandomEnabled(settings.disabledPals, PALETTE_COUNT, 0, PALETTE_COUNT, paletteInd, arduinoRandom);
        if (next >= 0) {
            Serial.print(F("pal->")); Serial.print(next);
            paletteInd = next;
            anim.setPalette(paletteInd);
            notify();
        }
    }
    Serial.println();
}
