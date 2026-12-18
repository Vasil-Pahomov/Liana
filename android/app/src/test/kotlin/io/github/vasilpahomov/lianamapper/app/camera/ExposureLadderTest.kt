package io.github.vasilpahomov.lianamapper.app.camera

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExposureLadderTest {
    private val ms = 1_000_000L

    /** a typical main camera: 13 us .. 0.9 s, ISO 50 .. 3200 */
    private val ladder = ExposureLadder(13_000L..900 * ms, 50..3200)

    private fun climb(from: ExposureSetting, direction: Int): List<ExposureSetting> {
        val steps = ArrayList<ExposureSetting>()
        var at = from
        while (true) {
            at = ladder.step(at, direction) ?: break
            steps += at
            check(steps.size < 50) { "the ladder does not end: $steps" }
        }
        return steps
    }

    @Test
    fun `a capture starts at 10 ms and the lowest sensitivity`() {
        assertEquals(ExposureSetting(10 * ms, 50), ladder.initial)
    }

    @Test
    fun `brighter - the exposure time first, then the sensitivity up to 8 times the lowest`() {
        val up = climb(ladder.initial, +1)
        assertEquals(
            listOf(
                ExposureSetting(20 * ms, 50),
                ExposureSetting(33 * ms, 50),
                ExposureSetting(33 * ms, 100),
                ExposureSetting(33 * ms, 200),
                ExposureSetting(33 * ms, 400),
            ),
            up,
        )
        assertEquals(400, ladder.maxIso)
    }

    @Test
    fun `the gain limit follows the lowest sensitivity and the camera's own limit`() {
        assertEquals(800, ExposureLadder(13_000L..900 * ms, 100..3200).maxIso)
        assertEquals(250, ExposureLadder(13_000L..900 * ms, 50..250).maxIso)
        assertEquals(100, ExposureLadder(13_000L..900 * ms, 100..100).maxIso)
    }

    @Test
    fun `darker - down to 5 ms and no further`() {
        assertEquals(listOf(ExposureSetting(5 * ms, 50)), climb(ladder.initial, -1))
        assertNull(ladder.step(ExposureSetting(5 * ms, 50), -1))
    }

    @Test
    fun `darker from a raised sensitivity lowers the sensitivity before the time`() {
        val down = climb(ExposureSetting(33 * ms, 400), -1)
        assertEquals(ExposureSetting(33 * ms, 200), down[0])
        assertEquals(ExposureSetting(33 * ms, 100), down[1])
        assertEquals(ExposureSetting(33 * ms, 50), down[2])
        assertEquals(ExposureSetting(16_500_000, 50), down[3])
        assertEquals(ExposureSetting(8_250_000, 50), down[4])
        assertEquals(ExposureSetting(5 * ms, 50), down[5])
        assertEquals(6, down.size)
    }

    @Test
    fun `a step that cannot be made by time alone is completed by sensitivity`() {
        // 30 ms -> 33 ms is only 10 %: the rest of the factor of two comes from the sensitivity
        val next = assertNotNull(ladder.step(ExposureSetting(30 * ms, 50), +1))
        assertEquals(33 * ms, next.exposureNs)
        assertEquals(91, next.iso)
        // and back: the sensitivity can give 1.82, the rest is left to the time
        val back = assertNotNull(ladder.step(next, -1))
        assertEquals(50, back.iso)
        assertEquals(33 * ms, back.exposureNs)
    }

    @Test
    fun `every step is about a factor of two and the time stays within 5 to 33 ms`() {
        for (start in listOf(ladder.initial, ExposureSetting(7 * ms, 50), ExposureSetting(33 * ms, 320))) {
            for (direction in listOf(+1, -1)) {
                var at = start
                for (next in climb(start, direction)) {
                    val change = if (direction > 0) next.product / at.product else at.product / next.product
                    assertTrue(change in 1.2..2.01, "$at -> $next is a factor of $change")
                    assertTrue(next.exposureNs in 5 * ms..33 * ms, "$next")
                    assertTrue(next.iso in 50..400, "$next")
                    at = next
                }
            }
        }
    }

    @Test
    fun `direction zero is no step`() {
        assertNull(ladder.step(ladder.initial, 0))
    }

    @Test
    fun `a setting outside the range is brought into it first`() {
        val next = assertNotNull(ladder.step(ExposureSetting(1 * ms, 10), +1))
        assertEquals(ExposureSetting(10 * ms, 50), next)
        assertEquals(ExposureSetting(33 * ms, 400), ladder.clamp(ExposureSetting(100 * ms, 100_000)))
    }

    @Test
    fun `the limits of the camera narrow the ladder`() {
        // a sensor that cannot expose longer than 20 ms
        val narrow = ExposureLadder(100_000L..20 * ms, 100..400)
        assertEquals(ExposureSetting(10 * ms, 100), narrow.initial)
        assertEquals(ExposureSetting(20 * ms, 100), narrow.step(narrow.initial, +1))
        assertEquals(ExposureSetting(20 * ms, 200), narrow.step(ExposureSetting(20 * ms, 100), +1))
        assertEquals(ExposureSetting(20 * ms, 400), narrow.step(ExposureSetting(20 * ms, 200), +1))
        assertNull(narrow.step(ExposureSetting(20 * ms, 400), +1))

        // a camera that cannot do anything within 5..33 ms keeps the nearest value it has
        val slow = ExposureLadder(50 * ms..100 * ms, 100..100)
        assertEquals(ExposureSetting(50 * ms, 100), slow.initial)
        assertNull(slow.step(slow.initial, +1))
        assertNull(slow.step(slow.initial, -1))
    }
}
