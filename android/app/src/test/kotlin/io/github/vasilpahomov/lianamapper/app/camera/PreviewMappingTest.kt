package io.github.vasilpahomov.lianamapper.app.camera

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PreviewMappingTest {
    private val eps = 1e-3

    private fun assertView(mapping: PreviewMapping, x: Double, y: Double, viewX: Double, viewY: Double) {
        assertEquals(viewX, mapping.viewX(x, y).toDouble(), eps, "x of ($x, $y)")
        assertEquals(viewY, mapping.viewY(x, y).toDouble(), eps, "y of ($x, $y)")
        val p = mapping.toView(x, y)
        assertEquals(viewX, p.x, eps)
        assertEquals(viewY, p.y, eps)
    }

    @Test
    fun `no rotation, the view has the aspect ratio of the image`() {
        val m = PreviewMapping(1600, 1200, 0, 800f, 600f)
        assertEquals(0.5f, m.scale)
        // the corners of the image are the outer corners of its corner pixels
        assertView(m, -0.5, -0.5, 0.0, 0.0)
        assertView(m, 1599.5, 1199.5, 800.0, 600.0)
        // the centre of the top left pixel is half a (scaled) pixel inside
        assertView(m, 0.0, 0.0, 0.25, 0.25)
        assertView(m, 799.5, 599.5, 400.0, 300.0)
    }

    @Test
    fun `a wider view gets bars at the sides`() {
        val m = PreviewMapping(1600, 1200, 0, 1000f, 600f)
        assertEquals(0.5f, m.scale)
        assertEquals(100f, m.contentLeft)
        assertEquals(0f, m.contentTop)
        assertEquals(800f, m.contentWidth)
        assertEquals(600f, m.contentHeight)
        assertView(m, -0.5, -0.5, 100.0, 0.0)
        assertView(m, 1599.5, 1199.5, 900.0, 600.0)
    }

    @Test
    fun `a phone in portrait - the landscape sensor image is turned by 90 degrees`() {
        // upright the image is 1200 x 1600; it fits the width of the view and leaves bars above and below
        val m = PreviewMapping(1600, 1200, 90, 1080f, 1920f)
        assertEquals(0.9f, m.scale)
        assertEquals(0f, m.contentLeft)
        assertEquals(240f, m.contentTop)
        assertEquals(1080f, m.contentWidth)
        assertEquals(1440f, m.contentHeight)
        // turned clockwise: the top left corner of the raw image goes to the top right of the view,
        assertView(m, -0.5, -0.5, 1080.0, 240.0)
        // its top right corner to the bottom right,
        assertView(m, 1599.5, -0.5, 1080.0, 1680.0)
        // its bottom left corner to the top left,
        assertView(m, -0.5, 1199.5, 0.0, 240.0)
        // and its bottom right corner to the bottom left
        assertView(m, 1599.5, 1199.5, 0.0, 1680.0)
        assertView(m, 799.5, 599.5, 540.0, 960.0)
    }

    @Test
    fun `upside down`() {
        val m = PreviewMapping(1600, 1200, 180, 800f, 600f)
        assertView(m, -0.5, -0.5, 800.0, 600.0)
        assertView(m, 1599.5, -0.5, 0.0, 600.0)
        assertView(m, 1599.5, 1199.5, 0.0, 0.0)
    }

    @Test
    fun `turned by 270 degrees`() {
        val m = PreviewMapping(1600, 1200, 270, 600f, 800f)
        assertEquals(0.5f, m.scale)
        // turned counter-clockwise: the top left corner of the raw image goes to the bottom left of the view
        assertView(m, -0.5, -0.5, 0.0, 800.0)
        assertView(m, 1599.5, -0.5, 0.0, 0.0)
        assertView(m, 1599.5, 1199.5, 600.0, 0.0)
        assertView(m, -0.5, 1199.5, 600.0, 800.0)
    }

    @Test
    fun `the rotation is taken modulo a full turn`() {
        assertEquals(270, PreviewMapping(4, 3, -90, 10f, 10f).rotationDegrees)
        assertEquals(90, PreviewMapping(4, 3, 450, 10f, 10f).rotationDegrees)
        assertFailsWith<IllegalArgumentException> { PreviewMapping(4, 3, 45, 10f, 10f) }
        assertFailsWith<IllegalArgumentException> { PreviewMapping(0, 3, 0, 10f, 10f) }
        assertFailsWith<IllegalArgumentException> { PreviewMapping(4, 3, 0, 0f, 10f) }
    }

    @Test
    fun `toImage undoes toView for every rotation`() {
        for (rotation in listOf(0, 90, 180, 270)) {
            val m = PreviewMapping(1600, 1200, rotation, 1080f, 2000f)
            for ((x, y) in listOf(0.0 to 0.0, 12.25 to 900.5, 1599.0 to 1199.0, 800.0 to 3.0)) {
                val back = m.toImage(m.viewX(x, y), m.viewY(x, y))
                // view coordinates are floats: a hundredth of a pixel is what is left of them
                assertEquals(x, back.x, 0.01, "x at $rotation")
                assertEquals(y, back.y, 0.01, "y at $rotation")
            }
        }
    }

    @Test
    fun `mapPoints maps a batch in place, as viewX and viewY do one by one`() {
        val m = PreviewMapping(1600, 1200, 90, 1080f, 1920f)
        val image = floatArrayOf(0f, 0f, 1599f, 0f, 800f, 600f, 12.5f, 1100.25f)
        val expected = FloatArray(image.size)
        for (i in 0 until image.size / 2) {
            expected[2 * i] = m.viewX(image[2 * i].toDouble(), image[2 * i + 1].toDouble())
            expected[2 * i + 1] = m.viewY(image[2 * i].toDouble(), image[2 * i + 1].toDouble())
        }
        val separate = FloatArray(image.size)
        m.mapPoints(image, separate)
        assertEquals(expected.toList(), separate.toList())
        // in place, and only the first points
        val inPlace = image.copyOf()
        m.mapPoints(inPlace, inPlace, count = 2)
        assertEquals(expected.toList().take(4) + image.toList().drop(4), inPlace.toList())
        assertFailsWith<IllegalArgumentException> { m.mapPoints(image, FloatArray(4)) }
    }

    @Test
    fun `the upright rotation follows the display`() {
        // a sensor mounted at 90 degrees, as on most phones
        assertEquals(90, PreviewMapping.uprightRotationDegrees(90, 0))
        assertEquals(0, PreviewMapping.uprightRotationDegrees(90, 90))
        assertEquals(270, PreviewMapping.uprightRotationDegrees(90, 180))
        assertEquals(180, PreviewMapping.uprightRotationDegrees(90, 270))
        assertEquals(270, PreviewMapping.uprightRotationDegrees(270, 0))
    }

    @Test
    fun `a tap on a bar maps outside the image`() {
        val m = PreviewMapping(1600, 1200, 90, 1080f, 1920f)
        // above the picture; for this rotation "up" in the view is towards negative x of the raw image
        val p = m.toImage(540f, 100f)
        assertEquals(true, p.x < -0.5)
    }
}
