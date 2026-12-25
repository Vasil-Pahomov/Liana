package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.model.FrameRole
import io.github.vasilpahomov.lianamapper.base.model.LedPattern
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CodingPlanTest {

    @Test
    fun `frame counts are 2K + 3`() {
        assertEquals(17, CodingPlan(100).frameCount)
        assertEquals(19, CodingPlan(200).frameCount)
        assertEquals(23, CodingPlan(1024).frameCount)
        // four bits at least, then one more bit at every power of two
        assertEquals(4, CodingPlan(1).bits)
        assertEquals(4, CodingPlan(16).bits)
        assertEquals(5, CodingPlan(17).bits)
        assertEquals(7, CodingPlan(128).bits)
        assertEquals(8, CodingPlan(129).bits)
        assertEquals(10, CodingPlan(1024).bits)
        assertEquals(11, CodingPlan(1025).bits)
        for (n in 1..1100) {
            val plan = CodingPlan(n)
            assertEquals(2 * plan.bits + 3, plan.frameCount, "N=$n")
            assertTrue((1 shl plan.bits) >= n, "N=$n does not fit into ${plan.bits} bits")
        }
    }

    @Test
    fun `the sequence is NONE, ALL, the pairs from the top bit down, ALL`() {
        for (n in listOf(1, 10, 100, 200, 1024)) {
            val plan = CodingPlan(n)
            val p = plan.patterns
            assertEquals(FrameRole.NONE, p[0].role)
            assertEquals(FrameRole.ALL, p[1].role)
            assertEquals(FrameRole.ALL, p.last().role)
            assertContentEquals(LedPattern.none(n), p[0].mask)
            assertContentEquals(LedPattern.all(n), p[1].mask)
            assertContentEquals(LedPattern.all(n), p.last().mask)
            for (k in 0 until plan.bits) {
                val bit = plan.bits - 1 - k
                val on = p[2 + 2 * k]
                val off = p[3 + 2 * k]
                assertEquals(FrameRole.BIT_ON, on.role)
                assertEquals(FrameRole.BIT_OFF, off.role)
                assertEquals(bit, on.bit)
                assertEquals(bit, off.bit)
                for (led in 0 until n) {
                    assertEquals(plan.isLit(led, bit), on.isLit(led), "N=$n bit=$bit led=$led")
                    assertEquals(!on.isLit(led), off.isLit(led), "N=$n bit=$bit led=$led: not the complement")
                }
            }
            for (pattern in p) assertEquals(LedPattern.maskSize(n), pattern.mask.size)
        }
    }

    @Test
    fun `every bit plane lights 40 to 60 percent of the LEDs`() {
        var worst = 0.5
        var worstAt = 0
        for (n in 8..1024) {
            val plan = CodingPlan(n)
            for (bit in 0 until plan.bits) {
                val lit = (0 until n).count { plan.isLit(it, bit) }
                val share = lit.toDouble() / n
                assertTrue(share in 0.4..0.6, "N=$n bit=$bit lights $lit LEDs")
                if (kotlin.math.abs(share - 0.5) > kotlin.math.abs(worst - 0.5)) {
                    worst = share
                    worstAt = n
                }
            }
        }
        println("coding: the least balanced plane over N = 8..1024 lights ${"%.3f".format(worst)} of the LEDs (N = $worstAt)")
    }

    @Test
    fun `codes are distinct, in range and decode back`() {
        for (n in listOf(1, 2, 7, 8, 9, 15, 16, 17, 100, 129, 200, 255, 256, 257, 600, 1000, 1024)) {
            val plan = CodingPlan(n)
            val seen = HashSet<Int>()
            for (led in 0 until n) {
                val code = plan.code(led)
                assertTrue(code in 0 until (1 shl plan.bits), "N=$n led=$led code=$code")
                assertTrue(seen.add(code), "N=$n: code $code twice")
                assertEquals(led, plan.ledOfCode(code))
                // the patterns spell the code, most significant bit first
                var spelled = 0
                for (k in 0 until plan.bits) {
                    spelled = (spelled shl 1) or (if (plan.patterns[2 + 2 * k].isLit(led)) 1 else 0)
                }
                assertEquals(code, spelled, "N=$n led=$led")
            }
            // the codes nobody carries
            for (code in 0 until (1 shl plan.bits)) {
                if (code !in seen) assertEquals(-1, plan.ledOfCode(code), "N=$n code=$code")
            }
            assertEquals(-1, plan.ledOfCode(-1))
            assertEquals(-1, plan.ledOfCode(1 shl plan.bits))
        }
    }

    @Test
    fun `the offset centres the codes`() {
        assertEquals(3, CodingPlan(10).offset)          // 16 codes, 10 used: 3..12
        assertEquals(14, CodingPlan(100).offset)        // 128 codes: 14..113
        assertEquals(28, CodingPlan(200).offset)        // 256 codes: 28..227
        assertEquals(0, CodingPlan(1024).offset)
        assertEquals(212, CodingPlan(600).offset)       // 1024 codes: 212..811
    }

    @Test
    fun `golden masks`() {
        val ten = CodingPlan(10)
        // ALL of 10 LEDs: bits 0..9, least significant first
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0x03), ten.patterns[1].mask)
        assertContentEquals(byteArrayOf(0x00, 0x00), ten.patterns[0].mask)
        // codes 3..12; bit 3 is set from code 8 up: LEDs 5..9
        assertContentEquals(byteArrayOf(0xE0.toByte(), 0x03), ten.patterns[2].mask)
        assertContentEquals(byteArrayOf(0x1F, 0x00), ten.patterns[3].mask)
        // bit 2: codes 4..7 and 12: LEDs 1..4 and 9
        assertContentEquals(byteArrayOf(0x1E, 0x02), ten.patterns[4].mask)
        assertContentEquals(byteArrayOf(0xE1.toByte(), 0x01), ten.patterns[5].mask)
        // bit 1: codes 3, 6, 7, 10, 11: LEDs 0, 3, 4, 7, 8
        assertContentEquals(byteArrayOf(0x99.toByte(), 0x01), ten.patterns[6].mask)
        // bit 0: the odd codes 3, 5, 7, 9, 11: LEDs 0, 2, 4, 6, 8
        assertContentEquals(byteArrayOf(0x55, 0x01), ten.patterns[8].mask)
        assertContentEquals(byteArrayOf(0xAA.toByte(), 0x02), ten.patterns[9].mask)

        // 16 LEDs fill the code space: code = index, the planes are the bits of the index
        val sixteen = CodingPlan(16)
        assertContentEquals(byteArrayOf(0x00, 0xFF.toByte()), sixteen.patterns[2].mask)
        assertContentEquals(byteArrayOf(0xF0.toByte(), 0xF0.toByte()), sixteen.patterns[4].mask)
        assertContentEquals(byteArrayOf(0xCC.toByte(), 0xCC.toByte()), sixteen.patterns[6].mask)
        assertContentEquals(byteArrayOf(0xAA.toByte(), 0xAA.toByte()), sixteen.patterns[8].mask)
    }

    @Test
    fun `the change between two patterns is counted in LEDs`() {
        val plan = CodingPlan(200)
        val p = plan.patterns
        assertEquals(1.0, plan.changeShare(p[0], p[1]))
        assertEquals(1.0, plan.changeShare(p[2], p[3]))
        assertEquals(0.5, plan.changeShare(p[1], p[2]))
        // complement of bit 7 against bit 6: only the ends of the code range change, 36 LEDs each
        assertEquals(0.36, plan.changeShare(p[3], p[4]), 1e-12)
        // just above a power of two that first transition changes next to nothing: 129 LEDs, one of them
        val odd = CodingPlan(129)
        assertEquals(1.0 / 129, odd.changeShare(odd.patterns[3], odd.patterns[4]), 1e-12)
    }

    @Test
    fun `an empty or an absurd garland is refused`() {
        assertFailsWith<IllegalArgumentException> { CodingPlan(0) }
        assertFailsWith<IllegalArgumentException> { CodingPlan(-5) }
        assertFailsWith<IllegalArgumentException> { CodingPlan(CodingPlan.MAX_LEDS + 1) }
        assertFailsWith<IllegalArgumentException> { CodingPlan(10).code(10) }
    }
}
