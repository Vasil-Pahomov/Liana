package io.github.vasilpahomov.lianamapper.vision

import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import kotlin.test.Test
import kotlin.test.assertEquals

/** The table of docs/mapping.md, section 6: the tests of a frame by the steadiness of the camera and the size of the spots. */
class MotionLimitsTest {

    @Test
    fun `a tripod keeps the tests of a still camera whatever the spots`() {
        for (core in listOf(0.0, 1.5, 5.0, 10.0)) {
            val l = MotionLimits.of(MotionTolerance.TRIPOD, core, 3)
            assertEquals(1.0, l.maxResidualPx)
            assertEquals(2.0, l.matchGatePx)
            assertEquals(0.6, l.minInlierShare)
            assertEquals(0.3, l.maxNeitherShare)
            assertEquals(0.35, l.maxFaultShare)
            assertEquals(0.1, l.minFaultNeitherShare)
            assertEquals(3, l.retries)
        }
    }

    @Test
    fun `steady hands and a free hand forgive more with larger spots, within bounds`() {
        // core radius -> residual, gate
        val steady = mapOf(0.0 to (1.0 to 2.0), 1.5 to (1.0 to 2.0), 3.0 to (1.2 to 2.0), 5.0 to (2.0 to 3.0), 10.0 to (2.0 to 3.0))
        for ((core, expected) in steady) {
            val l = MotionLimits.of(MotionTolerance.STEADY, core, 3)
            assertEquals(expected.first, l.maxResidualPx, 1e-9, "steady, core $core")
            assertEquals(expected.second, l.matchGatePx, 1e-9, "steady, core $core")
            assertEquals(0.5, l.minInlierShare)
            assertEquals(0.3, l.maxNeitherShare)
            assertEquals(3, l.retries)
        }
        val handHeld = mapOf(0.0 to (1.5 to 2.25), 1.5 to (1.5 to 2.25), 3.0 to (1.8 to 2.7), 5.0 to (3.0 to 4.0), 10.0 to (3.0 to 4.0))
        for ((core, expected) in handHeld) {
            val l = MotionLimits.of(MotionTolerance.HANDHELD, core, 3)
            assertEquals(expected.first, l.maxResidualPx, 1e-9, "hand-held, core $core")
            assertEquals(expected.second, l.matchGatePx, 1e-9, "hand-held, core $core")
            assertEquals(0.4, l.minInlierShare)
            assertEquals(0.4, l.maxNeitherShare)
            assertEquals(0.45, l.maxFaultShare)
            assertEquals(0.12, l.minFaultNeitherShare)
            assertEquals(5, l.retries)
        }
        // more retries asked for are kept
        assertEquals(7, MotionLimits.of(MotionTolerance.HANDHELD, 2.0, 7).retries)
    }
}
