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
// in the order of the rows. The last two columns are restartOnPaletteChange and needsMap.
const EffectInfo EFFECTS[] = {
    { ANIMATION_START_INDEX, "start",     "Начальная", createEffectStart,     true,  false },
    { 1,                     "run",       "Бег",       createEffectRun,       true,  false },
    { 2,                     "pixiedust", "Пыльца",    createEffectPixieDust, true,  false },
    { 3,                     "sparkr",    "Вспышки",   createEffectSparkr,    true,  false },
    { 4,                     "randcyc",   "Мерцание",  createEffectRandCyc,   true,  false },
    { 5,                     "stars",     "Звёзды",    createEffectStars,     false, false },
    { 6,                     "spread",    "Полосы",    createEffectSpread,    false, false },
    { 7,                     "fly",       "Полёт",     createEffectFly,       false, false },
    { 8,                     "pulse",     "Пульс",     createEffectPulse,     false, false },
    { 9,                     "static",    "Статика",   createEffectStatic,    false, false },
#if SUPPORT_MAP_EFFECTS
    { 10,                    "rings",     "Кольца",    createEffectRings,     false, true },
    { 11,                    "wave",      "Волна",     createEffectWave,      false, true },
    { 12,                    "spin",      "Вращение",  createEffectSpin,      false, true },
    { 13,                    "rise",      "Подъём",    createEffectRise,      false, true },
#endif
    { ANIMATION_MAGIC_INDEX, "magic",     "Магия",     createEffectMagic,     false, false },
    { ANIMATION_SOLID_INDEX, "solid",     "Сплошной цвет", createEffectSolid, false, false },
    { ANIMATION_OTA_INDEX,   "ota",       "OTA",       createEffectOTA,       false, false },
    { ANIMATION_MAP_INDEX,   "map",       "Карта",     createEffectMap,       false, false },
#if SUPPORT_MAP_EFFECTS
    { ANIMATION_MAPTEST_INDEX, "maptest", "Проверка карты", createEffectMapTest, false, true },
    // the picture itself is a color per LED and needs no positions, but nobody can paint it without them
    { ANIMATION_PAINT_INDEX, "paint",     "Рисование", createEffectPaint,     false, true },
#endif
    { ANIMATION_OFF_INDEX,   "off",       "Выкл",      createEffectOff,       false, false },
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
