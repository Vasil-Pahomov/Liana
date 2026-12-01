package io.github.vasilpahomov.lianamapper.capture

import kotlin.math.floor

/**
 * The power rule of the mapping patterns (docs/mapping.md, section 5.2).
 *
 * The unit limits the level of one pixel; a power supply or a thin feed wire is limited by the sum, and the
 * mapping patterns are the worst case for it: ALL lights every LED white. So the level is capped here, where
 * the pattern is chosen, from a total current the user allows.
 */
object PowerBudget {
    /** a WS2812B at full white, amperes */
    const val LED_FULL_WHITE_A = 0.060

    const val DEFAULT_BUDGET_A = 2.0

    /**
     * The highest level at which [litLeds] white LEDs stay within [budgetA]:
     * `255 * budget / (lit * 60 mA)`, at least 1 (the garland must show something) and never above [maxLevel].
     */
    fun levelCap(litLeds: Int, budgetA: Double, maxLevel: Int, ledCurrentA: Double = LED_FULL_WHITE_A): Int {
        val top = maxLevel.coerceIn(1, 255)
        if (litLeds <= 0 || ledCurrentA <= 0.0 || !budgetA.isFinite()) return top
        val byBudget = floor(255.0 * budgetA.coerceAtLeast(0.0) / (litLeds * ledCurrentA))
        return if (byBudget >= top) top else byBudget.toInt().coerceAtLeast(1)
    }

    /** The current [litLeds] white LEDs draw at [level], amperes. */
    fun currentA(litLeds: Int, level: Int, ledCurrentA: Double = LED_FULL_WHITE_A): Double =
        litLeds.coerceAtLeast(0) * ledCurrentA * level.coerceIn(0, 255) / 255.0

    /** LEDs lit by a mask (see LedPattern); bits beyond [ledCount] are ignored, as the unit ignores them. */
    fun litCount(mask: ByteArray, ledCount: Int): Int {
        var n = 0
        for (i in 0 until minOf(ledCount, mask.size * 8)) if ((mask[i shr 3].toInt() shr (i and 7)) and 1 == 1) n++
        return n
    }
}
