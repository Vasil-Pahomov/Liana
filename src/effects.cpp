#include "effects.h"

void Effect::attach(const EffectContext& ctx) {
    leds = ctx.leds;
    ledstmp = ctx.tmp;
    seq = ctx.seq;
    ledsNum = ctx.ledsNum;
    palette = ctx.palette;
    geo = ctx.geo;
}

// Single source of truth for effect ids, names and UI labels. The UI builds its lists from /api/catalog,
// in the order of the rows. The last column is needsMap.
const EffectInfo EFFECTS[] = {
    { ANIMATION_START_INDEX, "start",     "Начальная", createEffectStart,     false },
    { 1,                     "run",       "Бег",       createEffectRun,       false },
    { 2,                     "pixiedust", "Пыльца",    createEffectPixieDust, false },
    { 3,                     "sparkr",    "Вспышки",   createEffectSparkr,    false },
    { 4,                     "randcyc",   "Мерцание",  createEffectRandCyc,   false },
    { 5,                     "stars",     "Звёзды",    createEffectStars,     false },
    { 6,                     "spread",    "Полосы",    createEffectSpread,    false },
    { 7,                     "fly",       "Полёт",     createEffectFly,       false },
    { 8,                     "pulse",     "Пульс",     createEffectPulse,     false },
    { 9,                     "static",    "Статика",   createEffectStatic,    false },
#if SUPPORT_MAP_EFFECTS
    // 10 was "rings", which "run" has become on a mapped garland. The id stays free: the ids are in the saved
    // settings and in the MQTT commands of the users.
    { 11,                    "wave",      "Волна",     createEffectWave,      true },
    { 12,                    "spin",      "Вращение",  createEffectSpin,      true },
    { 13,                    "rise",      "Подъём",    createEffectRise,      true },
    { 14,                    "fire",      "Огонь",     createEffectFire,      true },
#endif
    { ANIMATION_MAGIC_INDEX, "magic",     "Магия",     createEffectMagic,     false },
    { ANIMATION_SOLID_INDEX, "solid",     "Сплошной цвет", createEffectSolid, false },
    { ANIMATION_OTA_INDEX,   "ota",       "OTA",       createEffectOTA,       false },
    { ANIMATION_MAP_INDEX,   "map",       "Карта",     createEffectMap,       false },
#if SUPPORT_MAP_EFFECTS
    { ANIMATION_MAPTEST_INDEX, "maptest", "Проверка карты", createEffectMapTest, true },
    // the picture itself is a color per LED and needs no positions, but nobody can paint it without them
    { ANIMATION_PAINT_INDEX, "paint",     "Рисование", createEffectPaint,     true },
#endif
    { ANIMATION_OFF_INDEX,   "off",       "Выкл",      createEffectOff,       false },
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
