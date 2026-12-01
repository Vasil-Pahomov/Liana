package io.github.vasilpahomov.lianamapper.app.ui.viewer

import io.github.vasilpahomov.lianamapper.base.math.Vec3
import io.github.vasilpahomov.lianamapper.base.model.Guidance
import io.github.vasilpahomov.lianamapper.base.model.LedPoint
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconStats
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ViewerScreenLogicTest {
    private val eps = 1e-6f

    @Test
    fun `the slice sits at a share of the range and is a share of it thick`() {
        val s = SliceTool.sweep(SweepAxis.Z, -1f..1f, position = 0.25f, thickness = 0.1f)
        assertEquals(SweepAxis.Z, s.axis)
        assertEquals(-0.5f, s.center, eps)
        assertEquals(0.1f, s.halfWidth, eps)
    }

    @Test
    fun `the slice stays inside the range and never vanishes`() {
        val low = SliceTool.sweep(SweepAxis.X, 0f..2f, position = -3f, thickness = 0.2f)
        assertEquals(0f, low.center, eps)
        val high = SliceTool.sweep(SweepAxis.X, 0f..2f, position = 7f, thickness = 0.2f)
        assertEquals(2f, high.center, eps)
        // a flat garland: every LED at one coordinate, still inside a slab of some width
        val flat = SliceTool.sweep(SweepAxis.Y, 0.3f..0.3f, position = 0.5f, thickness = 0.1f)
        assertEquals(0.3f, flat.center, eps)
        assertTrue(flat.halfWidth > 0f)
        val nan = SliceTool.sweep(SweepAxis.Y, 0f..1f, position = Float.NaN, thickness = Float.NaN)
        assertEquals(0.5f, nan.center, eps)
        assertEquals(SliceTool.DEFAULT_THICKNESS / 2f, nan.halfWidth, eps)
    }

    @Test
    fun `the slice picks the LEDs of a scene`() {
        val scene = MapScene(
            ledCount = 4,
            positions = floatArrayOf(0f, 0f, -1f, 0f, 0f, -0.1f, 0f, 0f, 0.1f, 0f, 0f, 1f),
            status = List(4) { LedStatus.MULTI_VIEW },
            views = IntArray(4),
            stations = emptyList(),
            hasAxis = false,
        )
        val middle = SliceTool.sweep(SweepAxis.Z, scene.extent(SweepAxis.Z), position = 0.5f, thickness = 0.2f)
        assertContentEquals(intArrayOf(1, 2), scene.ledsIn(middle))
        val top = SliceTool.sweep(SweepAxis.Z, scene.extent(SweepAxis.Z), position = 1f, thickness = 0.02f)
        assertContentEquals(intArrayOf(3), scene.ledsIn(top))
    }

    @Test
    fun `sigma is told in percent of the model height`() {
        val model = reconstruction(
            listOf(
                LedPoint(0, Vec3(0.0, 0.0, -1.0), LedStatus.MULTI_VIEW, sigma = 0.01),
                LedPoint(1, Vec3(0.0, 0.0, 1.0), LedStatus.TWO_VIEWS, sigma = Double.NaN),
                LedPoint(2, null, LedStatus.UNKNOWN, sigma = 0.5),
            ),
            height = 2.0,
        )
        assertEquals(0.5, assertNotNull(LedFacts.sigmaPercentOfHeight(model, 0)), 1e-12)
        assertNull(LedFacts.sigmaPercentOfHeight(model, 1))
        assertNull(LedFacts.sigmaPercentOfHeight(model, 2))
        assertNull(LedFacts.sigmaPercentOfHeight(model, 7))
        assertNull(LedFacts.sigmaPercentOfHeight(null, 0))
        assertNull(LedFacts.sigmaPercentOfHeight(model.copy(stats = model.stats.copy(modelHeight = Double.NaN)), 0))
    }

    @Test
    fun `a coordinate that prints as zero has no minus sign`() {
        fun printed(v: Float) = String.format(java.util.Locale.ROOT, "%.2f", LedFacts.coordinate(v))
        assertEquals("0.00", printed(-0.004f))
        assertEquals("0.00", printed(0.004f))
        assertEquals("0.00", printed(-0f))
        assertEquals("-0.01", printed(-0.006f))
        assertEquals("-0.65", printed(-0.65f))
        assertEquals("0.73", printed(0.73f))
    }

    private fun reconstruction(leds: List<LedPoint>, height: Double) = Reconstruction(
        ledCount = leds.size,
        leds = leds,
        stations = emptyList(),
        axis = null,
        stats = ReconStats(ledCount = leds.size, modelHeight = height),
        guidance = Guidance(advice = emptyList(), complete = false),
    )
}
