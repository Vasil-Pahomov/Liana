package io.github.vasilpahomov.lianamapper.base.model

import kotlin.test.Test
import kotlin.test.assertEquals

class DecodeOptionsTest {
    private val options = DecodeOptions()

    @Test
    fun `a usable station needs a fifth of the spots and at least eight LEDs`() {
        assertEquals(12, options.ledsNeeded(ledCount = 100, spots = 60))
        assertEquals(20, options.ledsNeeded(ledCount = 100, spots = 100))
        // a fifth of 41 is 8.2: 9 LEDs, not 8
        assertEquals(9, options.ledsNeeded(ledCount = 100, spots = 41))
        // a fifth of 45 is 9, give or take the rounding of the product
        assertEquals(9, options.ledsNeeded(ledCount = 100, spots = 45))
        assertEquals(8, options.ledsNeeded(ledCount = 100, spots = 20))
        assertEquals(8, options.ledsNeeded(ledCount = 100, spots = 0))
    }

    @Test
    fun `spots beyond the number of LEDs do not count`() {
        // the light of the LEDs on the needles of a live tree: 340 spots of a garland of 100
        assertEquals(20, options.ledsNeeded(ledCount = 100, spots = 340))
        assertEquals(20, options.ledsNeeded(ledCount = 100, spots = 100_000))
    }

    @Test
    fun `a short garland needs no more LEDs than it has`() {
        assertEquals(5, options.ledsNeeded(ledCount = 5, spots = 5))
        assertEquals(5, options.ledsNeeded(ledCount = 5, spots = 40))
        assertEquals(8, options.ledsNeeded(ledCount = 12, spots = 12))
    }

    @Test
    fun `the tunables are used as given`() {
        assertEquals(150, DecodeOptions(minLeds = 150).ledsNeeded(ledCount = 200, spots = 180))
        assertEquals(181, DecodeOptions(minDecodedShare = 1.0).ledsNeeded(ledCount = 200, spots = 181))
        assertEquals(200, DecodeOptions(minDecodedShare = 1.0).ledsNeeded(ledCount = 200, spots = 400))
    }
}
