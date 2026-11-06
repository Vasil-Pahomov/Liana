#include "player.h"
#include <ezTime.h>
#include "anim.h"
#include "settings.h"
#include "effects.h"
#include "palette.h"
#include "cycling.h"
#include "timeutil.h"
#include "time_of_day.h"

Player player;

extern Timezone tz;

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
    deadline = millis() + START_ANIMATION_MS;
    apply();
}

void Player::apply()
{
    anim.select(animInd, paletteInd);
    notify();
}

void Player::notify()
{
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
    s.brightness = settings.brightness;
    s.nightActive = nightActive;
    return s;
}

bool Player::isOn() const
{
    return animInd != ANIMATION_OFF_INDEX;
}

void Player::select(int animId, int palInd)
{
    if (findEffect(animId) == nullptr) return;
    if (palInd < 0 || palInd >= PALETTE_COUNT) return;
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
    deadline = millis() + settings.cycleMs();
    apply();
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
    settings.brightness = brightness;
    notify();
}

void Player::setAnimEnabled(int id, bool enabled)
{
    if (id < 0 || id >= ANIM_COUNT) return;
    // the start animation does not count: cycling needs one more enabled effect besides it
    int minEnabled = (settings.isAnimEnabled(ANIMATION_START_INDEX) && id != ANIMATION_START_INDEX) ? 2 : 1;
    if (!enabled && settings.enabledAnimsCount() <= minEnabled) return;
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
    if (timeStatus() != timeSet) return;
    setNight(isInDailyWindow(tz.hour() * 60 + tz.minute(), settings.nightStart, settings.nightEnd));
}

void Player::setNight(bool night)
{
    if (night == nightActive) return;
    nightActive = night;
    if (night) {
        dayBrightness = settings.brightness;
        settings.brightness = settings.nightBrightness;
        Serial.println(F("Night mode on"));
    } else {
        settings.brightness = dayBrightness;
        Serial.println(F("Night mode off"));
    }

    // the effect follows the night right away rather than at a later random change, which may be up to
    // CYCLE_SECONDS_MAX away; the start animation is left to finish and pickNext() takes over after it,
    // the magic effect chosen by hand is left alone
    if (animInd > ANIMATION_START_INDEX && animInd < ANIM_COUNT) {
        int next = -1;
        if (night) {
            next = settings.nightAnim;
        } else if (animInd == settings.nightAnim) {
            next = pickRandomEnabled(settings.disabledAnims, ANIM_COUNT, 1, ANIM_COUNT, animInd, arduinoRandom);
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
    // the strip that is off or being updated never changes by itself
    if (animInd == ANIMATION_OFF_INDEX || animInd == ANIMATION_OTA_INDEX) return;

    // checked every second rather than at each change, so that the night starts and ends on time
    // whatever the cycling interval is; elapsed time, unlike a deadline, stays correct however long
    // the strip has been off
    if (millis() - lastNightCheckMs >= 1000) {
        lastNightCheckMs = millis();
        nightModeUpdate();
    }

    if (!timeReached(deadline)) return;
    deadline = millis() + settings.cycleMs();
    pickNext();
}

// Either the effect or the palette changes, never both at once. Disabled items are skipped;
// the start animation (0) never comes up by itself. At night the night effect stays and only the palette changes.
void Player::pickNext()
{
    int enabledAnims = settings.enabledAnimsCount();
    bool changeAnim = !settings.isAnimEnabled(animInd)
        || (settings.isAnimEnabled(ANIMATION_START_INDEX) ? enabledAnims > 2 : enabledAnims > 1);
    bool changePal = (animInd != ANIMATION_START_INDEX)
        && (!settings.isPalEnabled(paletteInd) || settings.enabledPalsCount() > 1);

    if (nightActive) {
        // back to the night effect after the start animation or an effect chosen by hand
        changeAnim = (animInd != settings.nightAnim);
        if (changeAnim) changePal = false;
    } else if (changeAnim && changePal) {
        if (rngb() & 0x01) {
            changeAnim = false;
        } else {
            changePal = false;
        }
    }

    if (changeAnim) {
        int next = nightActive
            ? settings.nightAnim
            : pickRandomEnabled(settings.disabledAnims, ANIM_COUNT, 1, ANIM_COUNT, animInd, arduinoRandom);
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
