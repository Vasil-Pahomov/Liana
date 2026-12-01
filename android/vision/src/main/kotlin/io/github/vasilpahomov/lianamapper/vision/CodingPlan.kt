package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.model.FrameRole
import io.github.vasilpahomov.lianamapper.base.model.LedPattern

/**
 * The patterns a garland of [ledCount] LEDs shows at one station (docs/mapping.md, section 4).
 *
 * Every LED gets a [bits]-bit code, `code(i) = i + offset`. The offset centres the used codes in the code space,
 * which makes every bit plane light about half of the garland (never less than 40 % from 8 LEDs up), so that
 * neither a pattern nor its complement is a nearly dark frame.
 *
 * The sequence is NONE, ALL, then for every bit from the most significant to the least the plane (BIT_ON) and
 * its complement (BIT_OFF), then ALL again: `2 * bits + 3` patterns. There is no parity bit: on the simulated
 * garland it removed good and wrong observations in the same proportion.
 */
class CodingPlan(val ledCount: Int) {
    init {
        require(ledCount in 1..MAX_LEDS) { "ledCount must be 1..$MAX_LEDS, got $ledCount" }
    }

    /** Bits of a code: max(4, ceil(log2(ledCount))). */
    val bits: Int = maxOf(MIN_BITS, ceilLog2(ledCount))

    /** code(i) = i + offset */
    val offset: Int = ((1 shl bits) - ledCount) / 2

    /** The patterns in the order they are shown. */
    val patterns: List<LedPattern> = buildPatterns()

    /** 2 * bits + 3 */
    val frameCount: Int get() = patterns.size

    fun code(led: Int): Int {
        require(led in 0 until ledCount) { "LED $led is not in 0 until $ledCount" }
        return led + offset
    }

    /** The LED that carries [code], or -1 when no LED does. */
    fun ledOfCode(code: Int): Int {
        val led = code - offset
        return if (led in 0 until ledCount) led else -1
    }

    /** Whether [led] is lit in the BIT_ON pattern of [bit]. */
    fun isLit(led: Int, bit: Int): Boolean = (code(led) shr bit) and 1 == 1

    /** The share of the LEDs whose state differs between two patterns, 0..1. */
    internal fun changeShare(from: LedPattern, to: LedPattern): Double {
        var changed = 0
        for (led in 0 until ledCount) if (from.isLit(led) != to.isLit(led)) changed++
        return changed.toDouble() / ledCount
    }

    private fun buildPatterns(): List<LedPattern> {
        val list = ArrayList<LedPattern>(2 * bits + 3)
        list += LedPattern(LedPattern.none(ledCount), FrameRole.NONE)
        list += LedPattern(LedPattern.all(ledCount), FrameRole.ALL)
        for (bit in bits - 1 downTo 0) {
            val on = ByteArray(LedPattern.maskSize(ledCount))
            val off = ByteArray(LedPattern.maskSize(ledCount))
            for (led in 0 until ledCount) {
                val target = if (((led + offset) shr bit) and 1 == 1) on else off
                target[led shr 3] = (target[led shr 3].toInt() or (1 shl (led and 7))).toByte()
            }
            list += LedPattern(on, FrameRole.BIT_ON, bit)
            list += LedPattern(off, FrameRole.BIT_OFF, bit)
        }
        list += LedPattern(LedPattern.all(ledCount), FrameRole.ALL)
        return list
    }

    companion object {
        /** Short garlands still get 4 bits: with fewer planes a single bad pair would decide the whole code. */
        const val MIN_BITS = 4

        /** Far beyond any garland; keeps the codes and the masks comfortably inside an Int. */
        const val MAX_LEDS = 1 shl 16

        private fun ceilLog2(n: Int): Int {
            var k = 0
            while ((1 shl k) < n) k++
            return k
        }
    }
}
