package io.github.vasilpahomov.lianamapper.app.ui.viewer

import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ViewerPaletteTest {
    private val darkSurface = 0xFF121212.toInt()
    private val lightSurface = 0xFFFFFFFF.toInt()

    private fun red(argb: Int) = (argb shr 16) and 0xFF
    private fun green(argb: Int) = (argb shr 8) and 0xFF
    private fun blue(argb: Int) = argb and 0xFF

    /** hue in degrees, 0..360 */
    private fun hueOf(argb: Int): Double {
        val r = red(argb) / 255.0
        val g = green(argb) / 255.0
        val b = blue(argb) / 255.0
        val hi = max(r, max(g, b))
        val lo = min(r, min(g, b))
        val c = hi - lo
        if (c == 0.0) return 0.0
        val h = when (hi) {
            r -> ((g - b) / c).mod(6.0)
            g -> (b - r) / c + 2.0
            else -> (r - g) / c + 4.0
        }
        return h * 60.0
    }

    /** WCAG relative luminance */
    private fun luminance(argb: Int): Double {
        fun lin(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin(red(argb)) + 0.7152 * lin(green(argb)) + 0.0722 * lin(blue(argb))
    }

    private fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    private fun assertHue(expected: Double, argb: Int, message: String) {
        val h = hueOf(argb)
        // hue is circular: 359.5 is as good as 0
        val diff = ((h - expected).mod(360.0)).let { min(it, 360.0 - it) }
        assertTrue(diff < 2.0, "$message: hue $h, expected $expected")
    }

    @Test
    fun `HSL conversion of known colours`() {
        assertEquals(0xFFFF0000.toInt(), ViewerPalette.hslArgb(0.0, 1.0, 0.5))
        assertEquals(0xFF00FF00.toInt(), ViewerPalette.hslArgb(120.0, 1.0, 0.5))
        assertEquals(0xFF0000FF.toInt(), ViewerPalette.hslArgb(240.0, 1.0, 0.5))
        assertEquals(0xFF0000FF.toInt(), ViewerPalette.hslArgb(-120.0, 1.0, 0.5))
        assertEquals(0xFFFFFF00.toInt(), ViewerPalette.hslArgb(420.0, 1.0, 0.5))
        assertEquals(0xFF808080.toInt(), ViewerPalette.hslArgb(77.0, 0.0, 0.5))
        assertEquals(0xFFFFFFFF.toInt(), ViewerPalette.hslArgb(200.0, 0.7, 1.0))
        assertEquals(0xFF000000.toInt(), ViewerPalette.hslArgb(200.0, 0.7, 0.0))
    }

    @Test
    fun `the wire-order ramp runs from red at the first LED to violet at the last`() {
        for (dark in listOf(true, false)) {
            assertHue(0.0, ViewerPalette.indexArgb(0f, dark), "first, dark $dark")
            assertHue(135.0, ViewerPalette.indexArgb(0.5f, dark), "middle, dark $dark")
            assertHue(270.0, ViewerPalette.indexArgb(1f, dark), "last, dark $dark")
            assertEquals(ViewerPalette.indexArgb(0f, dark), ViewerPalette.indexArgb(-3f, dark))
            assertEquals(ViewerPalette.indexArgb(1f, dark), ViewerPalette.indexArgb(7f, dark))
        }
    }

    @Test
    fun `the height ramp runs from blue at the bottom through magenta to orange at the top`() {
        for (dark in listOf(true, false)) {
            assertHue(210.0, ViewerPalette.heightArgb(0f, dark), "bottom, dark $dark")
            assertHue(300.0, ViewerPalette.heightArgb(0.5f, dark), "middle, dark $dark")
            assertHue(30.0, ViewerPalette.heightArgb(1f, dark), "top, dark $dark")
        }
    }

    @Test
    fun `the first and the last ramp bucket hold the ends of the ramp`() {
        assertEquals(0, ViewerPalette.rampBucket(0f))
        assertEquals(ViewerPalette.RAMP_BUCKETS - 1, ViewerPalette.rampBucket(1f))
        assertEquals(0, ViewerPalette.rampBucket(-0.5f))
        assertEquals(ViewerPalette.RAMP_BUCKETS - 1, ViewerPalette.rampBucket(1.5f))
        assertEquals(0, ViewerPalette.rampBucket(Float.NaN))
        for (dark in listOf(true, false)) {
            val index = ViewerPalette.bucketColors(ColorMode.INDEX, dark)
            assertEquals(ViewerPalette.indexArgb(0f, dark), index.first())
            assertEquals(ViewerPalette.indexArgb(1f, dark), index.last())
            val height = ViewerPalette.bucketColors(ColorMode.HEIGHT, dark)
            assertEquals(ViewerPalette.heightArgb(0f, dark), height.first())
            assertEquals(ViewerPalette.heightArgb(1f, dark), height.last())
            val status = ViewerPalette.bucketColors(ColorMode.STATUS, dark)
            for ((b, s) in ViewerPalette.PLACED_STATUSES.withIndex()) {
                assertEquals(ViewerPalette.statusArgb(s, dark), status[b])
            }
        }
    }

    @Test
    fun `every placed LED gets the bucket of its mode, unplaced ones none`() {
        val nan = Float.NaN
        val scene = MapScene(
            ledCount = 4,
            positions = floatArrayOf(0f, 0f, -1f, nan, nan, nan, 0f, 0f, 0f, 0f, 0f, 1f),
            status = listOf(LedStatus.MULTI_VIEW, LedStatus.UNKNOWN, LedStatus.SINGLE_VIEW, LedStatus.INTERPOLATED),
            views = IntArray(4),
            stations = emptyList(),
            hasAxis = false,
        )
        val out = ByteArray(4)
        ViewerPalette.assignBuckets(scene, ColorMode.STATUS, out)
        assertContentEquals(byteArrayOf(0, -1, 2, 3), out)
        ViewerPalette.assignBuckets(scene, ColorMode.INDEX, out)
        assertContentEquals(byteArrayOf(0, -1, 10, 15), out)
        ViewerPalette.assignBuckets(scene, ColorMode.HEIGHT, out)
        assertContentEquals(byteArrayOf(0, -1, 8, 15), out)

        // all at one height: the middle of the ramp
        val flat = MapScene(2, floatArrayOf(0f, 0f, 0.3f, 1f, 0f, 0.3f), List(2) { LedStatus.TWO_VIEWS }, IntArray(2), emptyList(), false)
        val two = ByteArray(2)
        ViewerPalette.assignBuckets(flat, ColorMode.HEIGHT, two)
        assertContentEquals(byteArrayOf(8, 8), two)
        ViewerPalette.assignBuckets(flat, ColorMode.STATUS, two)
        assertContentEquals(byteArrayOf(1, 1), two)
    }

    @Test
    fun `the status colours differ and stand out from the surface of either theme`() {
        for (dark in listOf(true, false)) {
            val surface = if (dark) darkSurface else lightSurface
            val colors = ViewerPalette.PLACED_STATUSES.map { ViewerPalette.statusArgb(it, dark) }
            assertEquals(colors.size, colors.toSet().size, "distinct, dark $dark")
            for ((s, c) in ViewerPalette.PLACED_STATUSES.zip(colors)) {
                assertEquals(0xFF, c ushr 24, "$s opaque")
                assertTrue(contrast(c, surface) >= 3.0, "$s, dark $dark: contrast ${contrast(c, surface)}")
            }
        }
        // green, yellow, orange in that order of hue
        for (dark in listOf(true, false)) {
            val multi = hueOf(ViewerPalette.statusArgb(LedStatus.MULTI_VIEW, dark))
            val two = hueOf(ViewerPalette.statusArgb(LedStatus.TWO_VIEWS, dark))
            val single = hueOf(ViewerPalette.statusArgb(LedStatus.SINGLE_VIEW, dark))
            assertTrue(multi in 100.0..170.0, "green $multi")
            assertTrue(two in 45.0..65.0, "yellow $two")
            assertTrue(single in 15.0..40.0, "orange $single")
        }
    }

    @Test
    fun `the ramp colours stand out from the surface of either theme`() {
        for (dark in listOf(true, false)) {
            val surface = if (dark) darkSurface else lightSurface
            for (mode in listOf(ColorMode.INDEX, ColorMode.HEIGHT)) {
                for (c in ViewerPalette.bucketColors(mode, dark)) {
                    assertTrue(contrast(c, surface) >= 2.5, "$mode, dark $dark: ${Integer.toHexString(c)} contrast ${contrast(c, surface)}")
                }
            }
        }
    }

    @Test
    fun `withAlpha replaces the alpha only`() {
        assertEquals(0x80123456.toInt(), ViewerPalette.withAlpha(0xFF123456.toInt(), 128 / 255f))
        assertEquals(0x00123456, ViewerPalette.withAlpha(0xFF123456.toInt(), -1f))
        assertEquals(0xFF123456.toInt(), ViewerPalette.withAlpha(0x10123456, 2f))
    }
}
