#include "effects.h"

void Effect::attach(const EffectContext& ctx) {
    leds = ctx.leds;
    ledstmp = ctx.tmp;
    seq = ctx.seq;
    ledsNum = ctx.ledsNum;
    palette = ctx.palette;
    geo = ctx.geo;
}

// Single source of truth for effect ids, names and UI labels (in Russian, in English). The UI builds its lists
// from /api/catalog, in the order of the rows. The last columns are needsMap and needsTree; the latter is false
// where a row leaves it out.
const EffectInfo EFFECTS[] = {
    { ANIMATION_START_INDEX,   "start",     "Начальная",      "Start",       createEffectStart,     false },
    { 1,                       "run",       "Бег",            "Chase",       createEffectRun,       false },
    { 2,                       "pixiedust", "Пыльца",         "Pixie dust",  createEffectPixieDust, false },
    { 3,                       "sparkr",    "Вспышки",        "Sparks",      createEffectSparkr,    false },
    { 4,                       "randcyc",   "Мерцание",       "Twinkle",     createEffectRandCyc,   false },
    { 5,                       "stars",     "Звёзды",         "Stars",       createEffectStars,     false },
    { 6,                       "spread",    "Полосы",         "Spread",      createEffectSpread,    false },
    { 7,                       "fly",       "Полёт",          "Fly",         createEffectFly,       false },
    { 8,                       "pulse",     "Пульс",          "Pulse",       createEffectPulse,     false },
    { 9,                       "static",    "Статика",        "Static",      createEffectStatic,    false },
#if SUPPORT_MAP_EFFECTS
    { 11,                      "wave",      "Волна",          "Wave",        createEffectWave,      true },
    { 12,                      "spin",      "Вращение",       "Spin",        createEffectSpin,      true },
    { 13,                      "rise",      "Подъём",         "Rise",        createEffectRise,      true },
    { 14,                      "fire",      "Огонь",          "Fire",        createEffectFire,      true },
    // 10 was "rings" for three days of December 2026, which "run" does now: where the settings of those days
    // excluded "rings" from cycling, the schedule made of them excludes "circles"
    { 10,                      "circles",   "Круги",          "Circles",     createEffectCircles,   true },
    { 15,                      "drops",     "Капли",          "Drops",       createEffectDrops,     true },
    { 16,                      "searchlight", "Прожектор",    "Searchlight", createEffectSearchlight, true, true },
#endif
    { ANIMATION_MAGIC_INDEX,   "magic",     "Магия",          "Magic",       createEffectMagic,     false },
    { ANIMATION_SOLID_INDEX,   "solid",     "Сплошной цвет",  "Solid color", createEffectSolid,     false },
    { ANIMATION_OTA_INDEX,     "ota",       "OTA",            "OTA",         createEffectOTA,       false },
    { ANIMATION_MAP_INDEX,     "map",       "Карта",          "Map",         createEffectMap,       false },
#if SUPPORT_MAP_EFFECTS
    { ANIMATION_MAPTEST_INDEX, "maptest",   "Проверка карты", "Map test",    createEffectMapTest,   true },
    // the picture itself is a color per LED and needs no positions, but nobody can paint it without them
    { ANIMATION_PAINT_INDEX,   "paint",     "Рисование",      "Painting",    createEffectPaint,     true },
#endif
    { ANIMATION_OFF_INDEX,     "off",       "Выкл",           "Off",         createEffectOff,       false },
};

const int EFFECT_COUNT = sizeof(EFFECTS) / sizeof(EFFECTS[0]);

const EffectInfo* findEffect(int id) {
    for (int i = 0; i < EFFECT_COUNT; i++) {
        if (EFFECTS[i].id == id) return &EFFECTS[i];
    }
    return nullptr;
}

bool isValidAnimIndex(int animIndex)
{
    return animIndex != ANIMATION_OTA_INDEX && animIndex != ANIMATION_MAP_INDEX && findEffect(animIndex) != nullptr;
}
