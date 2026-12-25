#include "player.h"
#include <ezTime.h>
#include "anim.h"
#include "settings.h"
#include "effects.h"
#include "palette.h"
#include "cycling.h"
#include "timeutil.h"
#include "enable_mask.h"
#include "ledmap.h"

Player player;

extern Timezone tz;

// period of the check for a border of the schedule
static const unsigned long SCHEDULE_CHECK_MS = 1000;

static int arduinoRandom(int from, int to) {
    return (int)random(from, to);
}

void Player::begin()
{
    timed = minuteNow() >= 0;
    interval = intervalNow();
    intervalDue = true; // whether it is on or off is looked at after the start animation
    wantedBrightness = current().brightness;
    animInd = ANIMATION_START_INDEX;
    paletteInd = 0;
    while (!isEnabled(current().disabledPals, paletteInd, PALETTE_COUNT) && paletteInd < PALETTE_COUNT - 1) {
        paletteInd++;
    }
    deadline = millis() + START_ANIMATION_MS;
    geoVersion = ledmapVersion(); // anim.begin() has read the map
    apply();
}

bool Player::available(int animId) const
{
    const EffectInfo* info = findEffect(animId);
    return info != nullptr && (!info->needsMap || anim.mapped()) && (!info->needsTree || anim.tree());
}

// ---- What the player picks by itself: random cycling, what replaces an effect that cannot play.
// Any regular effect may need the LED map (EffectInfo::needsMap) or be left out of the build
// (SUPPORT_MAP_EFFECTS), so none of them is taken unchecked. NIGHT_ANIMATION_INDEX is the one that can always
// play: it stands in when nothing else is left. ----

// ScheduleInterval::disabledAnims holds 31 effects (SCHEDULE_ANIMS_ALL)
static_assert(ANIM_COUNT <= 31, "the masks of the effects hold 31 of them");

const ScheduleInterval& Player::current() const
{
    // `interval` is of the old schedule between a save of a shorter one and applySchedule()
    return settings.schedule.at[interval < settings.schedule.count ? interval : 0];
}

uint32_t Player::unavailableMask() const
{
    uint32_t mask = 0;
    for (int id = 1; id < ANIM_COUNT; id++) {
        if (!available(id)) mask |= (uint32_t)1 << id;
    }
    return mask;
}

uint32_t Player::cycleMask() const
{
    return cyclingMask(current().disabledAnims, unavailableMask(), ANIM_COUNT, 1, ANIM_COUNT, NIGHT_ANIMATION_INDEX);
}

int Player::pickAnim(int exclude) const
{
    return pickRandomEnabled(cycleMask(), ANIM_COUNT, 1, ANIM_COUNT, exclude, arduinoRandom);
}

int Player::fallbackAnim() const
{
    int next = pickAnim(-1);
    return next >= 0 ? next : ANIMATION_START_INDEX;
}

void Player::syncGeometry()
{
    unsigned version = ledmapVersion();
    if (version == geoVersion) return;
    geoVersion = version;
    anim.reloadGeometry();

    // The stub of the mapping mode needs no map, and selecting it anew would turn the strip dark in the middle of a
    // pattern. What the mode returns to is looked at by mapEnd().
    const EffectInfo* info = findEffect(animInd);
    if (info != nullptr && info->needsMap) {
        // The positions have changed under the running effect, which draws by them: it starts over on the new map,
        // or another one takes its place when there is none
        if (!available(animInd)) {
            animInd = fallbackAnim();
            holdFor(settings.cycleMs());
        }
        anim.select(animInd, paletteInd);
        // no crossfade: what is replaced was set up on the old positions and would fade out on the new ones
        anim.cutTransition();
    }
    notify();
}

// The strip that goes off keeps its brightness while it fades out
void Player::pushBrightness()
{
    if (isOn()) anim.setBrightness(wantedBrightness);
}

void Player::apply()
{
    pushBrightness();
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
    s.interval = interval;
    s.disabledAnims = current().disabledAnims & (((uint32_t)1 << ANIM_COUNT) - 1);
    s.disabledPals = current().disabledPals;
    s.brightness = wantedBrightness;
    s.ledsOk = anim.ready();
    s.solid = anim.solidParams();
    s.mapping = mapping();
    s.mapUsable = anim.mapped();
    s.mapTree = anim.tree();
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
    chosen = true;
    adoptInterval(); // chosen after the border, so it lasts until the next one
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
    // as a selection of the current effect with the new palette: the start animation keeps its own duration, and
    // is still followed by what the schedule says
    if (animInd != ANIMATION_START_INDEX) adoptInterval();
    start(animInd, paletteInd);
}

const char* Player::mapBegin()
{
    // an armed OTA shows its progress effect until the update arrives, so "current" covers "awaited" as well
    if (animInd == ANIMATION_OTA_INDEX) return "ota";
    if (!anim.ready()) return "nostrip";

    mapTouch();
    if (!mapping()) {
        mapPrevAnim = animInd;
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
    return scheduleMaxBrightness(settings.schedule);
}

void Player::mapEnd(const char* reason)
{
    if (!mapping()) return;

    // The map is usually stored during the mode and may have been removed in it: what can play is found out
    // before the effect is chosen
    syncGeometry();
    lastMapEnd = reason; // before start() notifies, the handler reads it
    Serial.printf(PSTR("Mapping ended: %s\n"), reason);
    if (intervalDue) {
        enterInterval(); // what was playing has had its time
        return;
    }
    // What was playing before the mode may have needed a map that is not there any more. The strip that was off
    // returns to off. The palette is the current one: it may have been changed meanwhile.
    start(available(mapPrevAnim) ? mapPrevAnim : fallbackAnim(), paletteInd);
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
    if (!intervalDue) deadline = millis() + ms;
}

void Player::setBrightness(int brightness)
{
    if (brightness < 0) brightness = 0;
    if (brightness > 255) brightness = 255;
    wantedBrightness = brightness;
    brightnessByHand = true;
    pushBrightness();
    notify();
}

Player::ApplyResult Player::applySettings(const Settings& before)
{
    ApplyResult result = APPLIED;

    // The mapping mode does not survive a save of the strip settings: the number of LEDs it told its owner at the
    // start may be different now. Ended first, so that what was playing before it is what starts on the new strip,
    // and the engine is never reallocated in the mode.
    mapEnd("settings");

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
                holdFor(settings.cycleMs());
            }
            anim.select(animInd, paletteInd);
        } else {
            // a restart gives a fresh, unfragmented heap, which may fit what this one does not;
            // the same strip that has already failed at start would fail again
            result = (wasReady || stripChanged) ? NEEDS_RESTART : NO_MEMORY;
        }
    }

    bool timed = animInd != ANIMATION_START_INDEX && animInd != ANIMATION_OFF_INDEX && animInd != ANIMATION_OTA_INDEX;
    if (settings.cycleSeconds != before.cycleSeconds && timed) {
        // the new interval counts from now, otherwise a shorter one would wait for the rest of the old one
        if (intervalDue) limitDeadline();
        else deadline = millis() + settings.cycleMs();
    }

    notify();
    return result;
}

void Player::applySchedule(const Schedule& before)
{
    // The two are compared rather than their indices: a border added or moved elsewhere changes nothing now
    const ScheduleInterval was = before.at[interval < before.count ? interval : 0];
    interval = intervalNow();
    const ScheduleInterval& is = current();

    // The highest level the mapping mode told its owner may be different now. It ends by the new schedule.
    bool wasDue = intervalDue;
    mapEnd("settings");
    // An interval that has not taken effect yet does so in its time, or has just done with the end of the mode
    if (wasDue) {
        notify();
        return;
    }

    if (is.brightness != was.brightness) {
        wantedBrightness = is.brightness;
        brightnessByHand = false;
        pushBrightness();
    }
    bool enter = is.on != was.on && is.on != isOn();
    // An effect chosen by hand that is not among the regular ones stays, and so does an excluded effect or
    // palette when the sets are what they were
    if (isOn() && is.on && animInd > ANIMATION_START_INDEX && animInd < ANIM_COUNT) {
        if (is.disabledAnims != was.disabledAnims && !isEnabled(cycleMask(), animInd, ANIM_COUNT)) enter = true;
        if (is.disabledPals != was.disabledPals && !isEnabled(is.disabledPals, paletteInd, PALETTE_COUNT)) enter = true;
    }
    // an update of the firmware goes on, see tick()
    if (enter && animInd != ANIMATION_OTA_INDEX) enterInterval();
    else notify();
}

void Player::setAnimEnabled(int id, bool enabled)
{
    if (id < 0 || id >= ANIM_COUNT) return;
    // nothing to change, nothing to write to the flash
    ScheduleInterval& row = settings.schedule.at[interval];
    if (isEnabled(row.disabledAnims, id, ANIM_COUNT) == enabled) return;
    uint32_t after = scheduleSeal(withEnabled(row.disabledAnims, id, ANIM_COUNT, enabled), ANIM_COUNT);
    if (!enabled) {
        // Refused when cycling would be left without an effect that is enabled and can play now. The start
        // animation is not cycled and does not count, nor does an effect that waits for the LED map.
        if (!hasEnabledOther(after | unavailableMask(), ANIM_COUNT, 1, ANIM_COUNT, -1)) return;
    }
    row.disabledAnims = after;
    settings.save();
    notify();
}

void Player::setPalEnabled(int index, bool enabled)
{
    if (index < 0 || index >= PALETTE_COUNT) return;
    ScheduleInterval& row = settings.schedule.at[interval];
    if (isEnabled(row.disabledPals, index, PALETTE_COUNT) == enabled) return;
    if (!enabled && enabledCount(row.disabledPals, PALETTE_COUNT) <= 1) return;
    row.disabledPals = withEnabled(row.disabledPals, index, PALETTE_COUNT, enabled);
    settings.save();
    notify();
}

int Player::minuteNow() const
{
    // timeNeedsSync is a clock that keeps running past a failed NTP refresh (no internet for over an hour):
    // accurate enough for the schedule, which would otherwise freeze
    if (timeStatus() == timeNotSet) return -1;
    // a single reading: tz.hour() and tz.minute() could fall on both sides of the turn of an hour
    time_t t = tz.now();
    // A clock that has never been set gets timeNeedsSync as well after an hour and a half without internet, and
    // counts from 1970
    if (t < 365L * 24 * 3600) return -1;
    return (int)(t / 60 % MINUTES_PER_DAY);
}

int Player::intervalNow() const
{
    if (settings.schedule.count <= 1) return 0;
    int minute = minuteNow();
    return minute < 0 ? scheduleUntimed(settings.schedule) : scheduleAt(settings.schedule, minute);
}

void Player::checkSchedule()
{
    // the time that has just become known is not a border
    bool border = timed;
    if (!timed) timed = minuteNow() >= 0;
    int now = intervalNow();
    if (now == interval) return;
    interval = now;
    intervalDue = true;
    if (border) brightnessByHand = false;
    if (!border && chosen) {
        // what was chosen by hand stays, the rest is taken from the interval it turned out to be
        adoptInterval();
        pushBrightness();
    } else {
        limitDeadline();
    }
    Serial.printf(PSTR("Schedule: interval %d\n"), interval);
    notify(); // the sets the clients see are those of this interval from now on
}

void Player::limitDeadline()
{
    unsigned long latest = millis() + settings.cycleMs();
    if ((long)(deadline - latest) > 0) deadline = latest;
}

void Player::adoptInterval()
{
    if (!intervalDue) return;
    intervalDue = false;
    if (!brightnessByHand) wantedBrightness = current().brightness;
}

void Player::enterInterval()
{
    adoptInterval();
    if (!current().on) {
        if (isOn()) start(ANIMATION_OFF_INDEX, paletteInd);
        else notify();
        return;
    }
    deadline = millis() + settings.cycleMs();
    if (!pickNext()) {
        // the only effect with the only palette goes on
        pushBrightness();
        notify();
    }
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

    // Checked every second whatever is playing: also in the mapping mode and while the strip is being updated,
    // when the interval has to wait
    if (millis() - lastScheduleCheckMs >= SCHEDULE_CHECK_MS) {
        lastScheduleCheckMs = millis();
        checkSchedule();
    }

    // The mapping mode ends by its watchdog only, never by cycling. Checked before everything below that
    // returns early or picks an effect: the strip that was off before the mode must return to off.
    if (mapping()) {
        if (timeReached(mapDeadline)) mapEnd("timeout");
        return;
    }

    // the strip that is being updated never changes by itself
    if (animInd == ANIMATION_OTA_INDEX) return;

    // nor does the one that is off, until the next border; there is nothing to finish then
    if (animInd == ANIMATION_OFF_INDEX) {
        if (intervalDue) enterInterval();
        return;
    }

    // Nor does the painted picture, whether its page is open or not: it stays until something else is selected or
    // a border comes.
    if (animInd == ANIMATION_PAINT_INDEX && !intervalDue) {
        // kept in the recent past: a deadline weeks old would look like one in the future (timeReached())
        if (timeReached(deadline)) deadline = millis();
        return;
    }

    if (!timeReached(deadline)) return;
    if (intervalDue) {
        enterInterval();
        return;
    }
    deadline = millis() + settings.cycleMs();
    pickNext();
}

// Either the effect or the palette changes, not both at once, unless neither may stay: an effect that cycling would
// not pick (the start animation, an interactive one whose page is gone, one excluded in this interval, the stand-in
// once the effects it stood in for can play again) and an excluded palette give way right away. Disabled items are
// skipped, and so are the effects that cannot play (see cycleMask()); the start animation (0) never comes up by
// itself, and NIGHT_ANIMATION_INDEX comes up although it is excluded only when nothing else can play.
bool Player::pickNext()
{
    const uint32_t anims = cycleMask(), pals = current().disabledPals;
    bool changeAnim = animInd == ANIMATION_START_INDEX || !isEnabled(anims, animInd, ANIM_COUNT);
    bool changePal = !isEnabled(pals, paletteInd, PALETTE_COUNT);
    if (!changeAnim && !changePal) {
        changeAnim = hasEnabledOther(anims, ANIM_COUNT, 1, ANIM_COUNT, animInd);
        changePal = hasEnabledOther(pals, PALETTE_COUNT, 0, PALETTE_COUNT, paletteInd);
        if (changeAnim && changePal) {
            changeAnim = (rngb() & 0x01) == 0;
            changePal = !changeAnim;
        }
    }

    int nextAnim = changeAnim ? pickAnim(animInd) : -1;
    int nextPal = changePal ? pickRandomEnabled(pals, PALETTE_COUNT, 0, PALETTE_COUNT, paletteInd, arduinoRandom) : -1;
    if (nextAnim < 0 && nextPal < 0) return false;
    if (nextAnim >= 0) animInd = nextAnim;
    if (nextPal >= 0) paletteInd = nextPal;
    Serial.printf(PSTR("anim=%d pal=%d\n"), animInd, paletteInd);
    apply();
    return true;
}
