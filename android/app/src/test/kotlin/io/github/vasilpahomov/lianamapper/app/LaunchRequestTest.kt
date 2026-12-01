package io.github.vasilpahomov.lianamapper.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LaunchRequestTest {
    @Test
    fun `a plain launch asks for nothing`() {
        assertNull(LaunchRequest.of(demo = false, autorun = false, stations = 8, stepDeg = 30.0))
    }

    @Test
    fun `demo alone opens the demo without a run`() {
        assertEquals(LaunchRequest(autorun = false, stations = 8, stepDeg = 45.0), LaunchRequest.of(true, false, null, null))
    }

    @Test
    fun `the autorun takes the count and the step given`() {
        assertEquals(LaunchRequest(autorun = true, stations = 6, stepDeg = 30.0), LaunchRequest.of(true, true, 6, 30.0))
        // the autorun runs in the demo only: asking for it alone means the demo
        assertEquals(LaunchRequest(autorun = true, stations = 8, stepDeg = -40.0), LaunchRequest.of(false, true, null, -40.0))
    }

    @Test
    fun `unusable numbers fall back to the defaults`() {
        val expected = LaunchRequest(autorun = true, stations = LaunchRequest.DEFAULT_STATIONS, stepDeg = LaunchRequest.DEFAULT_STEP_DEG)
        assertEquals(expected, LaunchRequest.of(true, true, 0, 0.0))
        assertEquals(expected, LaunchRequest.of(true, true, -3, Double.NaN))
        assertEquals(expected, LaunchRequest.of(true, true, null, Double.POSITIVE_INFINITY))
    }
}
