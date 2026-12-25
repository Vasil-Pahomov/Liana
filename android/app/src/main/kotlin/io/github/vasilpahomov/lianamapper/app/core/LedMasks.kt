package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.base.model.LedPattern

/**
 * The mask that lights [leds] of a garland of [ledCount] LEDs, LSB first as the unit takes it (see LedPattern):
 * LED i is bit (i and 7) of byte (i shr 3). Indices outside the garland are left out.
 */
fun ledMask(ledCount: Int, leds: IntArray): ByteArray {
    require(ledCount >= 0) { "ledCount $ledCount" }
    val mask = ByteArray(LedPattern.maskSize(ledCount))
    for (led in leds) {
        if (led !in 0 until ledCount) continue
        mask[led shr 3] = (mask[led shr 3].toInt() or (1 shl (led and 7))).toByte()
    }
    return mask
}
